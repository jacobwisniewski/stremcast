package local.cuecast
import androidx.test.platform.app.InstrumentationRegistry
import com.antonkarpenko.ffmpegkit.*
import fi.iki.elonen.NanoHTTPD
import org.junit.Test
import java.io.File
import java.net.URL

class NativeTest {
    @Test fun externalPlayer(){
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        for(scheme in listOf("https","http")){
            val view=android.content.Intent(android.content.Intent.ACTION_VIEW)
                .setDataAndType(android.net.Uri.parse("$scheme://example.invalid/download?id=sample"),"video/*")
                .setPackage(ctx.packageName)
            check(view.resolveActivity(ctx.packageManager)?.className==Main::class.java.name)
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
    @Test fun multipleCaptions()=fixture(false,true)
    private fun fixture(uhd:Boolean,multi:Boolean=false){
        val inst=InstrumentationRegistry.getInstrumentation()
        val bytes=inst.context.assets.open(if(uhd)"uhd.mkv" else if(multi)"tracks.mkv" else "a.mkv").readBytes()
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
                check(tracks.size==4 && tracks[0].default && tracks[1].sdh && tracks[2].forced)
                check(chooseCaption(tracks,"eng","")==2)
                check(chooseCaption(tracks,"eng","Forced")==4)
                check(chooseCaption(tracks,"spa","")==5)
            }
            val chosen=chooseCaption(tracks,"eng",if(multi)"SDH" else "")
            var attempts=0
            do {
            val result=FFmpegKit.executeWithArguments(command(source.link,dir,chosen,1,uhd,0))
            check(ReturnCode.isSuccess(result.returnCode)){result.output}
            attempts++
            if(hasVideo(dir))break
            check(uhd && attempts<=MAX_RETRIES){"No video after $attempts attempts"}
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
        } finally {server.stop();source.stop();origin.stop();dir.deleteRecursively()}
    }
}
