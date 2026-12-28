package local.cuecast
import androidx.test.platform.app.InstrumentationRegistry
import com.antonkarpenko.ffmpegkit.*
import fi.iki.elonen.NanoHTTPD
import org.junit.Test
import java.io.File
import java.net.URL

class NativeTest {
    @Test fun castRouteFromUi(){
        val inst=InstrumentationRegistry.getInstrumentation()
        val host=java.net.InetAddress.getByName("10.0.2.2")
        val relay=Server(inst.targetContext.cacheDir,true)
        val latch=java.util.concurrent.CountDownLatch(1)
        var result:Result<String>?=null
        try {
            inst.runOnMainSync {
                val previous=android.os.StrictMode.getThreadPolicy()
                try {
                    android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.Builder().detectNetwork().penaltyDeathOnNetwork().build())
                    openRelay(host,relay){ result=it;latch.countDown() }
                } finally {android.os.StrictMode.setThreadPolicy(previous)}
            }
            check(latch.await(10,java.util.concurrent.TimeUnit.SECONDS))
            val address=requireNotNull(result).getOrThrow()
            val playlist=URL("http://$address:${relay.listeningPort}${relay.path}master.m3u8").readText()
            check(playlist.contains("stream_vtt.m3u8") && playlist.contains("stream.m3u8"))
        } finally {relay.stop()}
    }
    @Test fun externalPlayer(){
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        for(scheme in listOf("https","http","content","file")){
            for(type in listOf("video/*","video/mp4","video/x-matroska","application/x-matroska","application/mp4","application/octet-stream")){
                if(type=="application/octet-stream" && scheme in listOf("file","content"))continue
                val view=android.content.Intent(android.content.Intent.ACTION_VIEW)
                    .setDataAndType(android.net.Uri.parse("$scheme://example.invalid/download?id=sample"),type)
                for(browsable in listOf(false,true)){
                    if(browsable)view.addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                    check(ctx.packageManager.queryIntentActivities(view,android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                        .any{it.activityInfo.name==Main::class.java.name}){"Missing $scheme $type $browsable"}
                }
            }
        }
    }
    @Test fun redirectAndSeek(){
        val origin=object:NanoHTTPD("127.0.0.1",0){
            override fun serve(s:IHTTPSession):Response{
                if(s.uri=="/link")return newFixedLengthResponse(Response.Status.REDIRECT,"text/plain","").apply{
                    addHeader("Location","http://127.0.0.1:$listeningPort/movie?key=test")
                }
                check(s.queryParameterString=="key=test" && s.headers["range"]=="bytes=2-")
                return newFixedLengthResponse(Response.Status.PARTIAL_CONTENT,"video/mp4","cde").apply{
                    addHeader("Content-Range","bytes 2-4/5")
                }
            }
        }
        origin.start()
        val proxy=Source("http://127.0.0.1:${origin.listeningPort}/link")
        try{
            proxy.start()
            val c=URL(proxy.link).openConnection() as java.net.HttpURLConnection
            c.setRequestProperty("Range","bytes=2-")
            check(c.responseCode==206 && c.getHeaderField("Content-Range")=="bytes 2-4/5")
            check(c.inputStream.bufferedReader().use{it.readText()}=="cde")
        }finally {proxy.stop();origin.stop()}
    }
    @Test fun nativePlayback()=fixture(false)
    @Test fun uhdPlayback(){repeat(3){fixture(true)}}
    @Test fun hdrAudio(){
        for(voice in 1..2){
            val start=android.os.SystemClock.elapsedRealtime()
            fixture(true,audio=voice,hdr=true)
            android.util.Log.i("FormatBench","HDR voice=$voice ms=${android.os.SystemClock.elapsedRealtime()-start}")
        }
    }
    @Test fun multipleCaptions()=fixture(false,true)
    @Test fun audioCommentary()=fixture(false,true,7)
    @Test fun audioOriginal()=fixture(false,true,1)
    @Test fun wideFull()=fixture(false,wide=Output.FULL)
    @Test fun wideHD()=fixture(false,wide=Output.HD)
    @Test fun wideSoftware()=fixture(false,wide=Output.SD)
    private fun fixture(uhd:Boolean,multi:Boolean=false,audio:Int=6,wide:Output?=null,hdr:Boolean=false){
        val inst=InstrumentationRegistry.getInstrumentation()
        val bytes=inst.context.assets.open(if(hdr)"hdr.mkv" else if(wide!=null)"wide.mkv" else if(uhd)"uhd.mkv" else if(multi)"tracks.mkv" else "a.mkv").readBytes()
        val origin=object:NanoHTTPD("127.0.0.1",0){
            override fun serve(s:IHTTPSession)=newFixedLengthResponse(Response.Status.OK,"video/x-matroska",bytes.inputStream(),bytes.size.toLong())
        }
        origin.start()
        val source=Source("http://127.0.0.1:${origin.listeningPort}/movie")
        val dir=kotlin.io.path.createTempDirectory(inst.targetContext.cacheDir.toPath(),"test").toFile()
        val server=Server(dir,!uhd)
        try {
            source.start()
            val probe=FFprobeKit.getMediaInformation(source.link)
            check(probe.mediaInformation?.streams?.any{it.codec==(if(uhd)"hevc" else "subrip")}==true){probe.output}
            val tracks=probe.mediaInformation!!.streams.filter{it.type=="subtitle"}.map{it.track()}
            if(multi){
                val voices=probe.mediaInformation!!.streams.filter{it.type=="audio"}.map{it.track()}
                check(voices.size==3 && voices[0].original && voices[1].code=="spa" && voices[2].commentary)
                check(tracks.size==4 && tracks[0].default && tracks[1].sdh && tracks[2].forced)
                check(chooseCaption(tracks,"eng","")==2)
                check(chooseCaption(tracks,"eng","Forced")==4)
                check(chooseCaption(tracks,"spa","")==5)
            }
            val chosen=chooseCaption(tracks,"eng",if(multi)"SDH" else "")
            val encoder=if(wide==Output.SD)android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .first{it.isEncoder && it.isSoftwareOnly && "video/avc" in it.supportedTypes}.name else null
            var attempts=0
            do {
            val result=FFmpegKit.executeWithArguments(command(source.link,dir,chosen,if(multi || hdr)audio else 1,uhd || wide!=null,0,wide?:Output.FULL,encoder))
            check(ReturnCode.isSuccess(result.returnCode)){result.output}
            attempts++
            if(hasVideo(dir))break
            check((uhd || wide!=null) && attempts<=MAX_RETRIES){"No video after $attempts attempts"}
            dir.listFiles()?.forEach{it.delete()}
            } while(true)
            android.util.Log.i("CueTest","Attempts: $attempts")
            server.start()
            val base="http://127.0.0.1:${server.listeningPort}${server.path}"
            if(!uhd)check(URL(base+"stream0.vtt").readText().contains(if(multi)"[Door opens]" else "Hello"))
            check(URL(base+"stream0.ts").readBytes().first().toInt()==71)
            val segment=File(dir,"stream0.ts")
            val report=FFprobeKit.getMediaInformation(segment.path)
            val out=report.mediaInformation!!.streams
            check(out.any{it.codec=="h264" && (!uhd || it.height==1080L)}){report.output.take(500)}
            check(out.any{it.codec=="aac"})
            if(wide!=null)check(out.any{it.codec=="h264" && it.width==wide.width.toLong() && it.height==wide.height.toLong()})
            if(multi){
                // Each language has a distinct tone. Count positive zero crossings in one second.
                val pcm=File(dir,"voice.pcm")
                val decoded=FFmpegKit.executeWithArguments(arrayOf("-i",segment.path,"-ss","0.5","-t","1","-vn","-ac","1","-ar","8000","-f","s16le",pcm.path))
                check(ReturnCode.isSuccess(decoded.returnCode))
                val samples=java.nio.ByteBuffer.wrap(pcm.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val hz=(1 until samples.limit()).count{samples[it-1]<0 && samples[it]>=0}
                val expected=mapOf(1 to 440,6 to 880,7 to 660).getValue(audio)
                check(kotlin.math.abs(hz-expected)<8){"Track $audio expected $expected Hz, decoded $hz Hz"}
            }
        } finally {server.stop();source.stop();origin.stop();dir.deleteRecursively()}
    }
}
