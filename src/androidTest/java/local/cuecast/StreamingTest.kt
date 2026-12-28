package local.cuecast

import android.graphics.SurfaceTexture
import android.os.SystemClock.elapsedRealtime
import android.view.Surface
import androidx.media3.common.*
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import com.antonkarpenko.ffmpegkit.FFmpegKit
import fi.iki.elonen.NanoHTTPD
import java.io.FilterInputStream
import java.net.InetAddress
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test

class StreamingTest {
    private class Consumer(val playing:CountDownLatch) {
        val texture=SurfaceTexture(false)
        val surface=Surface(texture)
        lateinit var player:ExoPlayer
        val end=CompletableFuture<Long>()
        var first=-1L
        var stalls=0
        var caption=-1L
        var lastCue=-1L
        fun absolute():Long {
            val timeline=player.currentTimeline
            val shift=if(timeline.isEmpty)0 else timeline.getWindow(0,Timeline.Window()).positionInFirstPeriodMs
            return player.currentPosition+shift
        }
        fun start(ctx:android.content.Context,item:MediaItem,preview:Boolean){
            player=ExoPlayer.Builder(ctx).build()
            player.volume=0f
            player.setVideoSurface(surface)
            if(preview)player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).build()
            player.addListener(object:Player.Listener{
                override fun onRenderedFirstFrame(){if(first<0){first=elapsedRealtime();playing.countDown()}}
                override fun onPlaybackStateChanged(state:Int){
                    if(state==Player.STATE_BUFFERING && first>=0)stalls++
                    if(state==Player.STATE_ENDED)end.complete(absolute())
                }
                override fun onCues(group:CueGroup){
                    if(group.cues.any{it.text.toString().contains("Hello")})caption=absolute()
                    if(group.cues.any{it.text.toString().contains("Last")})lastCue=absolute()
                }
                override fun onPlayerError(error:PlaybackException){end.completeExceptionally(error)}
            })
            player.setMediaItem(item,0)
            player.prepare()
            player.play()
        }
        fun close(){
            if(::player.isInitialized)player.release()
            surface.release()
            texture.release()
        }
    }

    @Test fun twoPlayersWithStall(){
        val options=InstrumentationRegistry.getArguments()
        val profiles=if(options.getString("compare")=="true"){
            listOf("baseline","short","probe","interleave","combined","production")
        }else{
            List(options.getString("runs","1").toInt().coerceIn(1,10)){"production"}
        }
        val failures=profiles.mapNotNull { profile ->
            runCatching{runPlayback(profile)}.exceptionOrNull()?.also{android.util.Log.e("StreamBench",profile,it)}
        }
        failures.firstOrNull()?.let{throw it}
    }

    private fun runPlayback(profile:String){
        val inst=InstrumentationRegistry.getInstrumentation()
        val ctx=inst.targetContext
        val hd=InstrumentationRegistry.getArguments().getString("hd")=="true"
        val seconds=InstrumentationRegistry.getArguments().getString("seconds","40").toLong()
        val asset=if(hd)"stress.mkv" else "stall.mkv"
        val length=inst.context.assets.open(asset).use{it.available().toLong()}
        val requests=AtomicInteger()
        val playing=CountDownLatch(2)
        val stall=CompletableFuture<Long>()
        val origin=object:NanoHTTPD("127.0.0.1",0){
            override fun serve(s:IHTTPSession):Response{
                requests.incrementAndGet()
                val body=object:FilterInputStream(inst.context.assets.open(asset)){
                    var pos=0L
                    override fun read(b:ByteArray,off:Int,len:Int):Int {
                        if(pos>=length*3/5 && !stall.isDone){
                            playing.await(10,TimeUnit.SECONDS)
                            if(stall.complete(elapsedRealtime()))Thread.sleep(4000)
                        }
                        Thread.sleep(if(hd)2 else 10)
                        return super.read(b,off,len).also{if(it>0)pos+=it}
                    }
                }
                return newFixedLengthResponse(Response.Status.OK,"video/x-matroska",body,length)
            }
        }
        val dir=SessionFiles.create(ctx.noBackupFilesDir)
        val relay=Server(dir,true,0,"en")
        origin.start()
        val source=Source("http://127.0.0.1:${origin.listeningPort}/video")
        val tv=Consumer(playing)
        val phone=Consumer(playing)
        val start=elapsedRealtime()
        var session:com.antonkarpenko.ffmpegkit.FFmpegSession?=null
        try{
            source.start()
            val address=CompletableFuture<String>()
            openRelay(InetAddress.getByName("10.0.2.2"),relay){it.fold(address::complete,address::completeExceptionally)}
            val host=address.get(5,TimeUnit.SECONDS)
            val args=command(source.playback(relay),dir,2,1,false,0,copyAudio=true).toMutableList()
            if(profile!="production"){
                // Restore the v0.2.16 settings before each isolated experiment.
                val delta=args.indexOf("-max_interleave_delta")
                args.subList(delta,delta+2).clear()
                args[args.indexOf("-hls_time")+1]=if(profile=="short" || profile=="combined")"2" else "4"
                if(profile=="probe")args.addAll(args.indexOf("-i"),listOf("-analyzeduration","500000","-probesize","1048576"))
                if(profile in listOf("interleave","combined"))args.addAll(args.indexOf("-f"),listOf("-max_interleave_delta","1000000"))
            }
            session=FFmpegKit.executeWithArgumentsAsync(args.toTypedArray()){}
            while(!relay.buffered()){
                check(elapsedRealtime()-start<20000){session.output}
                Thread.sleep(50)
            }
            val buffered=elapsedRealtime()-start
            inst.runOnMainSync {
                tv.start(ctx,MediaItem.fromUri(relay.playbackUrl(host)),false)
                phone.start(ctx,relay.previewItem(),true)
            }
            val deadline=elapsedRealtime()+(seconds+30)*1000
            while(!tv.end.isDone && elapsedRealtime()<deadline){
                inst.runOnMainSync{relay.window.playedMs=tv.absolute()}
                Thread.sleep(150)
            }
            val ends=listOf(tv,phone).map{it.end.get(seconds+30,TimeUnit.SECONDS)}
            inst.runOnMainSync {
                val players=listOf(tv,phone)
                for(p in players){
                    val frames=p.player.videoDecoderCounters?.renderedOutputBufferCount?:0
                    android.util.Log.i("StreamBench","profile=$profile player=${if(p===tv)"tv" else "phone"} requests=${requests.get()} ready=$buffered first=${p.first-start} stallAt=${stall.getNow(-1)-start} stalls=${p.stalls} cue=${p.caption} last=${p.lastCue} frames=$frames ends=$ends")
                }
                for(p in players){
                    check(stall.getNow(-1)>=p.first)
                    check((p.player.videoDecoderCounters?.renderedOutputBufferCount?:0)>800)
                    check(p.caption in 850..1150)
                    if(seconds>40)check(kotlin.math.abs(p.lastCue-(seconds-5)*1000)<=150)
                    check(p.stalls==0){"$profile had ${p.stalls} stalls"}
                }
            }
            check(stall.isDone && requests.get()==1 && ends.all{it in seconds*1000-500..seconds*1000+1000})
        }finally{
            inst.runOnMainSync{tv.close();phone.close()}
            session?.cancel()
            relay.stop();source.stop();origin.stop();dir.deleteRecursively()
        }
    }
}
