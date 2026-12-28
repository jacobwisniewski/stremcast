package local.cuecast

import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.SystemClock.elapsedRealtime
import android.view.Surface
import androidx.media3.common.*
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.antonkarpenko.ffmpegkit.FFmpegKit
import fi.iki.elonen.NanoHTTPD
import java.util.concurrent.*
import org.junit.Test

class InteractionTest {
    private val inst=InstrumentationRegistry.getInstrumentation()
    private val ctx=inst.targetContext
    private val bytes=inst.context.assets.open("tracks.mkv").use{it.readBytes()}
    private val origin=object:NanoHTTPD("127.0.0.1",0){
        override fun serve(s:IHTTPSession):Response{
            val start=s.headers["range"]?.substringAfter("=")?.substringBefore("-")?.toIntOrNull()
            val pos=start?:0
            val length=bytes.size-pos
            return newFixedLengthResponse(if(start==null)Response.Status.OK else Response.Status.PARTIAL_CONTENT,
                "video/x-matroska",bytes.inputStream(pos,length),length.toLong()).apply{
                if(start!=null)addHeader("Content-Range","bytes $pos-${bytes.lastIndex}/${bytes.size}")
                addHeader("Accept-Ranges","bytes")
            }
        }
    }
    private val url get()="http://127.0.0.1:${origin.listeningPort}/movie"

    @Test fun returnPosition(){
        origin.start()
        try{
            val intent=Intent(ctx,Main::class.java).setAction(Intent.ACTION_VIEW)
                .setDataAndType(android.net.Uri.parse(url),"video/*").putExtra("position",3500)
            ActivityScenario.launchActivityForResult<Main>(intent).use{ scenario ->
                val deadline=elapsedRealtime()+15000
                var loaded=false
                while(!loaded && elapsedRealtime()<deadline){
                    scenario.onActivity{a->
                        val views=ArrayList<android.view.View>()
                        a.window.decorView.findViewsWithText(views,"Stop and return",android.view.View.FIND_VIEWS_WITH_TEXT)
                        loaded=views.isNotEmpty()
                    }
                    Thread.sleep(100)
                }
                check(loaded)
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                scenario.onActivity{it.finish()}
                val result=scenario.result
                check(result.resultCode==android.app.Activity.RESULT_OK)
                check(result.resultData?.getIntExtra("position",-1)==3500)
                check(result.resultData?.action=="com.mxtech.intent.result")
            }
        }finally{origin.stop()}
    }

    @Test fun tracksAndSeek(){
        origin.start()
        val source=Source(url)
        val texture=SurfaceTexture(false)
        val surface=Surface(texture)
        val player=CompletableFuture<ExoPlayer>()
        val ready=LinkedBlockingQueue<Long>()
        val cues=LinkedBlockingQueue<String>()
        try{
            source.start()
            inst.runOnMainSync{
                val p=ExoPlayer.Builder(ctx).build()
                player.complete(p)
                p.volume=0f
                p.setVideoSurface(surface)
                p.addListener(object:Player.Listener{
                    override fun onPlaybackStateChanged(state:Int){
                        if(state==Player.STATE_READY)ready.offer(elapsedRealtime())
                    }
                    override fun onCues(group:CueGroup){
                        group.cues.forEach{cues.offer(it.text.toString())}
                    }
                })
            }
            val p=player.get()
            for((voice,sub) in listOf(1 to 2,7 to 3)){
                val dir=kotlin.io.path.createTempDirectory(ctx.cacheDir.toPath(),"switch").toFile()
                val relay=Server(dir,true)
                val start=elapsedRealtime()
                try{
                    relay.start()
                    val result=FFmpegKit.executeWithArguments(command(source.playback(relay),dir,sub,voice,false,0,copyAudio=true))
                    check(hasVideo(dir)){result.output}
                    relay.window.refresh()
                    ready.clear()
                    cues.clear()
                    inst.runOnMainSync{p.setMediaItem(relay.previewItem(),0);p.prepare();p.play()}
                    val first=requireNotNull(ready.poll(10,TimeUnit.SECONDS))
                    check(cues.poll(5,TimeUnit.SECONDS)==if(sub==2)"Hello" else "[Door opens]")
                    android.util.Log.i("InteractionBench","voice=$voice sub=$sub reloadMs=${first-start}")
                    inst.runOnMainSync{p.pause()}
                    for(target in listOf(6000L,2000L,5000L)){
                        check(relay.window.contains(target))
                        ready.clear()
                        val begin=elapsedRealtime()
                        inst.runOnMainSync{p.seekTo(target)}
                        val end=requireNotNull(ready.poll(5,TimeUnit.SECONDS))
                        inst.runOnMainSync{check(kotlin.math.abs(p.currentPosition-target)<150)}
                        android.util.Log.i("InteractionBench","target=$target seekMs=${end-begin}")
                    }
                }finally{
                    inst.runOnMainSync{p.stop();p.clearMediaItems()}
                    relay.stop()
                    dir.deleteRecursively()
                }
            }
        }finally{
            inst.runOnMainSync{player.getNow(null)?.release()}
            surface.release();texture.release();source.stop();origin.stop()
        }
    }
}
