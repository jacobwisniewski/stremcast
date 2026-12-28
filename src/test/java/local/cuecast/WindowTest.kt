package local.cuecast

import org.junit.Test
import java.io.File

class WindowTest {
    @Test fun slideAndPause(){
        val root=kotlin.io.path.createTempDirectory().toFile()
        try{
            val stale=File(root,"streaming/cast-old").apply{mkdirs()}
            val dir=SessionFiles.create(root)
            check(!stale.exists())
            val window=PlaybackWindow(dir)
            val file=File(dir,"stream.m3u8")
            fun slide(seq:Int){
                file.writeText("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:$seq\n"+"#EXTINF:4.000,\n".repeat(10))
                window.refresh()
            }
            slide(0)
            check(window.contains(1000) && !window.contains(40000))
            slide(2)
            check(window.startMs==8000L && !window.contains(1000) && window.contains(10000))
            val stream=window.pace(byteArrayOf(42).inputStream())
            val read=java.util.concurrent.CompletableFuture.supplyAsync{stream.read(ByteArray(1))}
            Thread.sleep(200)
            check(!read.isDone)
            window.playedMs=30000
            check(read.get(2,java.util.concurrent.TimeUnit.SECONDS)==1)
        }finally{root.deleteRecursively()}
    }
}
