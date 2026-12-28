package local.cuecast

import org.junit.Test
import org.junit.Assert.*
import java.io.File
import java.net.*
import fi.iki.elonen.NanoHTTPD

class RelayTest {
    @Test fun disabled(){
        val dir=kotlin.io.path.createTempDirectory().toFile()
        val server=Server(dir,false)
        try {
            server.start()
            val root="http://127.0.0.1:${server.listeningPort}"
            assertFalse(URL(root+server.path+"master.m3u8").readText().contains("SUBTITLES"))
            assertEquals(404,(URL(root+"/master.m3u8").openConnection() as HttpURLConnection).responseCode)
            assertFalse(command("http://example.invalid",dir,null,null,false,0).contains("webvtt"))
        } finally {server.stop();dir.deleteRecursively()}
    }
    @Test fun retryFromWideScreenPosition(){
        assertEquals(listOf(null,Output.FULL,Output.HD,Output.SD),outputPlan(false))
        assertEquals(listOf(Output.FULL,Output.HD,Output.SD),outputPlan(true))
        for(output in outputPlan(true).filterNotNull()){
            val args=command("https://example.invalid/movie",File("."),7,3,true,2795000L,output).toList()
            assertTrue(args.containsAll(listOf("2795.0","0:7","0:3","webvtt","aac","h264_mediacodec")))
            assertTrue(args[args.indexOf("-vf")+1].contains("pad=${output.width}:${output.height}:"))
        }
    }
    @Test fun conversionPlan(){
        val args=command("http://example.invalid",File("."),5,2,true,30500).toList()
        assertTrue(args.containsAll(listOf("30.5","0:5","0:2","h264_mediacodec","webvtt")))
    }
    @Test fun embedded(){
        val temp=kotlin.io.path.createTempDirectory().toFile()
        val input=object:NanoHTTPD("127.0.0.1",0){
            override fun serve(s:IHTTPSession):Response {
                val f=File(temp,"fixture.mkv")
                return newFixedLengthResponse(Response.Status.OK,"video/x-matroska",f.inputStream(),f.length())
            }
        }
        input.start()
        val source=Source("http://127.0.0.1:${input.listeningPort}/movie")
        val server=Server(temp,true)
        fun run(vararg args:String){
            val p=ProcessBuilder(listOf(System.getenv("FFMPEG") ?: "ffmpeg","-loglevel","error")+args).redirectErrorStream(true).start()
            assertEquals(p.inputStream.bufferedReader().readText(),0,p.waitFor())
        }
        try{
            val srt=File(temp,"track.srt")
            srt.writeText("1\n00:00:01,000 --> 00:00:03,000\nHello café\n")
            val mkv=File(temp,"fixture.mkv")
            run("-f","lavfi","-i","color=d=5","-f","lavfi","-i","sine=d=5","-i",srt.path,"-c:v","libx264","-g","50","-c:a","aac","-c:s","srt",mkv.path)
            source.start()
            run(*command(source.link,temp,2,1,false,0,buffered=false))
            server.start()
            val base="http://127.0.0.1:${server.listeningPort}${server.path}"
            fun get(name:String)=URL(base+name).readText()
            assertTrue(get("master.m3u8").contains("stream_vtt.m3u8"))
            for(name in listOf("stream.m3u8","stream_vtt.m3u8")){
                assertTrue(get(name).startsWith("#EXTM3U\n#EXT-X-START:TIME-OFFSET=0\n"))
            }
            assertTrue(get("stream.m3u8").contains("stream0.ts"))
            assertTrue(get("stream_vtt.m3u8").contains("stream0.vtt"))
            assertTrue(get("stream0.vtt").contains("Hello café"))
            assertTrue(get("stream0.vtt").contains("00:01.080 --> 00:03.080"))
            assertEquals(71,URL(base+"stream0.ts").readBytes()[0].toInt())
            assertEquals(404,(URL(base+"fixture.mkv").openConnection() as HttpURLConnection).responseCode)
        } finally {source.stop();input.stop();server.stop();temp.deleteRecursively()}
    }
}

class PlaybackTest {
    @Test fun clock(){
        assertEquals(126000L,captionClock(0))
        assertEquals(148500L,captionClock(250))
        assertEquals(81000L,captionClock(-500))
        assertEquals(8589610592L,captionClock(-5000))
    }
    @Test fun resume(){
        assertEquals(0L,resumePoint(-100,10000))
        assertEquals(5000L,resumePoint(5000,10000))
        assertEquals(0L,resumePoint(9999,10000))
        assertNotEquals(progressKey("A"),progressKey("B"))
    }
}

class ConnectionTest {
    @Test fun recover(){
        assertEquals(LinkAction.WAIT,linkAction(false,false,false,false,false))
        assertEquals(LinkAction.TRACK,linkAction(true,true,true,true,true))
        assertEquals(LinkAction.RELOAD,linkAction(true,true,false,true,false))
    }
    @Test fun avoidTakeover(){
        assertEquals(LinkAction.LEAVE,linkAction(true,true,false,true,true))
        assertEquals(LinkAction.LEAVE,linkAction(true,false,false,true,false))
    }
}

class TimeDisplayTest {
    @Test fun movieTimes(){
        assertEquals("0:00",clockText(-1))
        assertEquals("0:59",clockText(59999))
        assertEquals("1:00:00",clockText(3600000))
        assertEquals("2:03:15",clockText(7395000))
    }
}
