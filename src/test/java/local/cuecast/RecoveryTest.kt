package local.cuecast

import fi.iki.elonen.NanoHTTPD
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test

class RecoveryTest {
    @Test fun network(){
        val bytes=ByteArray(512*1024){(it*31).toByte()}
        for(mode in listOf("normal","disconnect","wrong","expired","slow")){
            val calls=AtomicInteger()
            val origin=object:NanoHTTPD("127.0.0.1",0){
                override fun serve(s:IHTTPSession):Response{
                    val attempt=calls.incrementAndGet()
                    if(mode=="expired")return newFixedLengthResponse(Response.Status.FORBIDDEN,"text/plain","Expired")
                    if(mode=="slow")Thread.sleep(300)
                    if(attempt==1){
                        val count=if(mode=="normal" || mode=="slow")bytes.size else 65536
                        return newFixedLengthResponse(Response.Status.OK,"video/mp4",
                            bytes.inputStream(0,count),bytes.size.toLong()).apply{closeConnection(true);addHeader("ETag","\"movie\"")}
                    }
                    check(s.headers["range"]=="bytes=65536-524287")
                    check(s.headers["if-range"]=="\"movie\"")
                    return newFixedLengthResponse(Response.Status.PARTIAL_CONTENT,"video/mp4",
                        bytes.inputStream(65536,bytes.size-65536),(bytes.size-65536).toLong()).apply{
                        addHeader("Content-Range","bytes ${if(mode=="wrong")0 else 65536}-524287/524288")
                    }
                }
            }
            origin.start()
            val source=Source("http://127.0.0.1:${origin.listeningPort}/movie")
            try{
                source.start()
                val start=System.nanoTime()
                val result=runCatching{URL(source.link).openConnection().apply{readTimeout=3000}.getInputStream().use{it.readBytes()}}.getOrNull()
                val ok=result?.contentEquals(bytes)==true
                println("Network $mode ${(System.nanoTime()-start)/1000000} ms requests=${calls.get()} complete=$ok")
                check(ok==(mode in listOf("normal","disconnect","slow")))
                check(calls.get()==when(mode){"disconnect"->2;"wrong"->3;else->1})
            }finally{source.stop();origin.stop()}
        }
    }
}
