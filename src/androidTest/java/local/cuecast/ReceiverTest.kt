package local.cuecast

import android.graphics.SurfaceTexture
import android.view.Surface
import androidx.media3.common.*
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.test.platform.app.InstrumentationRegistry
import com.antonkarpenko.ffmpegkit.*
import fi.iki.elonen.NanoHTTPD
import java.net.InetAddress
import java.util.concurrent.*
import org.junit.Test

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ReceiverTest {
    @Test fun playFromRelay(){
        val inst=InstrumentationRegistry.getInstrumentation()
        val ctx=inst.targetContext
        val bytes=inst.context.assets.open("tracks.mkv").readBytes()
        val origin=object:NanoHTTPD("127.0.0.1",0){
            override fun serve(s:IHTTPSession)=newFixedLengthResponse(Response.Status.OK,"video/x-matroska",bytes.inputStream(),bytes.size.toLong())
        }
        origin.start()
        val source=Source("http://127.0.0.1:${origin.listeningPort}/movie")
        val dir=kotlin.io.path.createTempDirectory(ctx.cacheDir.toPath(),"receiver").toFile()
        val relay=Server(dir,true)
        val route=CompletableFuture<String>()
        val cue=CompletableFuture<Long>()
        val ended=CompletableFuture<Long>()
        val texture=SurfaceTexture(false)
        val surface=Surface(texture)
        var player:ExoPlayer?=null
        try{
            source.start()
            val streams=FFprobeKit.getMediaInformation(source.link).mediaInformation!!.streams
            val sub=chooseCaption(streams.filter{it.type=="subtitle"}.map{it.track()},"eng","SDH")
            val audio=streams.first{it.type=="audio" && it.track().code=="spa"}.track().id
            val host=InetAddress.getByName("10.0.2.2")
            inst.runOnMainSync{openRelay(host,relay){it.fold(route::complete,route::completeExceptionally)}}
            val address=route.get(10,TimeUnit.SECONDS)
            val job=FFmpegKit.executeWithArgumentsAsync(command(source.link,dir,sub,audio,false,0)){}
            val start=System.nanoTime()
            while(!dir.resolve("stream_vtt.m3u8").exists() || !dir.resolve("stream.m3u8").exists()){
                check(System.nanoTime()-start<20_000_000_000L){job.output}
                Thread.sleep(100)
            }
            val url="http://$address:${relay.listeningPort}${relay.path}master.m3u8"
            inst.runOnMainSync {
                val p=ExoPlayer.Builder(ctx).build()
                player=p
                p.volume=0f
                p.setVideoSurface(surface)
                p.addListener(object:Player.Listener{
                    override fun onCues(c:CueGroup){
                        if(c.cues.any{it.text.toString().contains("[Door opens]")})cue.complete(p.currentPosition)
                    }
                    override fun onPlaybackStateChanged(state:Int){
                        if(state==Player.STATE_ENDED)ended.complete(p.currentPosition)
                    }
                    override fun onPlayerError(error:PlaybackException){
                        cue.completeExceptionally(error);ended.completeExceptionally(error)
                    }
                })
                p.setMediaSource(HlsMediaSource.Factory(DefaultHttpDataSource.Factory()).createMediaSource(MediaItem.fromUri(url)))
                p.prepare()
                p.play()
            }
            val at=cue.get(20,TimeUnit.SECONDS)
            check(at in 500L..1600L){"Caption at $at"}
            var paused=0L
            inst.runOnMainSync{player!!.pause();paused=player!!.currentPosition}
            Thread.sleep(500)
            inst.runOnMainSync{check(player!!.currentPosition-paused<150);player!!.play()}
            val finish=ended.get(25,TimeUnit.SECONDS)
            check(finish in 9500L..11000L)
            inst.runOnMainSync{
                val video=player!!.videoDecoderCounters?.renderedOutputBufferCount?:0
                val sound=player!!.audioDecoderCounters?.renderedOutputBufferCount?:0
                android.util.Log.i("ReceiverTest","cue=$at end=$finish frames=$video audio=$sound")
                check(video>100 && sound>100)
            }
        }finally{
            inst.runOnMainSync{player?.release()}
            surface.release();texture.release()
            relay.stop();source.stop();origin.stop();dir.deleteRecursively()
        }
    }
}
