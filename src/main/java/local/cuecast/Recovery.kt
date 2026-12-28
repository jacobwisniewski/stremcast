package local.cuecast

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

internal fun connectVideo(url:String, range:String?, validator:String?=null):HttpURLConnection {
    val connection=URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout=15000
    connection.readTimeout=30000
    connection.setRequestProperty("Accept-Encoding","identity")
    if(range!=null)connection.setRequestProperty("Range",range)
    if(validator!=null)connection.setRequestProperty("If-Range",validator)
    return connection
}

// Keep the downstream HTTP response open while a new upstream request fills its exact tail.
internal class RecoveringBody(private val url:String, private var connection:HttpURLConnection):InputStream(){
    private val length=connection.contentLengthLong
    private val range=Regex("bytes (\\d+)-(\\d+)/(\\d+)")
    private val initial=connection.getHeaderField("Content-Range")?.let{range.matchEntire(it)}?.groupValues
    private val start=initial?.get(1)?.toLongOrNull() ?: 0L
    private val total=initial?.get(3)?.toLongOrNull() ?: length
    private val validator=connection.getHeaderField("ETag")?.takeUnless{it.startsWith("W/")}
        ?: connection.getHeaderField("Last-Modified")
    private val canResume=length>0 && (connection.responseCode==200 || initial!=null)
    private var body=connection.inputStream
    private var received=0L
    private var retries=0
    @Volatile private var closed=false

    override fun read():Int {
        val one=ByteArray(1)
        return if(read(one,0,1)<0)-1 else one[0].toInt() and 255
    }

    override fun read(buffer:ByteArray,off:Int,len:Int):Int {
        if(len==0)return 0
        while(!closed){
            try {
                val n=body.read(buffer,off,len)
                if(n>=0){received+=n;return n}
                if(!canResume || received>=length)return -1
            }catch(e:IOException){
                if(!canResume || received>=length || closed)throw e
            }
            connection.disconnect()
            while(true){
                if(closed || retries>=2)throw IOException("Video transfer interrupted")
                try { Thread.sleep(250L shl retries++) }
                catch(e:InterruptedException){throw java.io.InterruptedIOException()}
                val next=connectVideo(url,"bytes=${start+received}-${start+length-1}",validator)
                try {
                    val code=next.responseCode
                    if(code==401 || code==403 || code==410)retries=2
                    val expected="bytes ${start+received}-${start+length-1}/$total"
                    if(closed || code!=206 || next.getHeaderField("Content-Range")!=expected ||
                        (next.contentLengthLong>=0 && next.contentLengthLong!=length-received))
                        throw IOException("Invalid resume range")
                    body=next.inputStream
                    connection=next
                    break
                }catch(e:IOException){
                    next.disconnect()
                    if(retries>=2)throw e
                }
            }
        }
        throw IOException("Closed")
    }
    override fun close(){
        closed=true
        try{body.close()}finally{connection.disconnect()}
    }
}
