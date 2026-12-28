package local.cuecast

import java.io.File
import java.io.FilterInputStream
import java.io.InputStream

// FFmpeg can read far ahead when the next subtitle is minutes away.
// Pause the source, including during a user pause, before the reader falls out of the window.
class PlaybackWindow(private val dir:File){
    @Volatile var playedMs=0L
    @Volatile var closed=false
    @Volatile var startMs=0L
        private set
    @Volatile var endMs=0L
        private set
    private var sequence=0
    private var durations=emptyList<Long>()

    @Synchronized fun refresh(){
        val text=try{File(dir,"stream.m3u8").readText()}catch(_:java.io.IOException){return}
        val next=text.substringAfter("#EXT-X-MEDIA-SEQUENCE:","").substringBefore('\n').trim().toIntOrNull()?:return
        val parts=text.lineSequence().filter{it.startsWith("#EXTINF:")}.map{
            (it.substringAfter(':').substringBefore(',').toDouble()*1000).toLong()
        }.toList()
        if(next<sequence || parts.isEmpty())return
        startMs+=durations.take(next-sequence).sum()
        sequence=next
        durations=parts
        endMs=startMs+parts.sum()
    }
    fun contains(ms:Long)=ms>=startMs && ms+1000<endMs
    fun pace(input:InputStream)=object:FilterInputStream(input){
        private var untilCheck=0
        override fun read(b:ByteArray,off:Int,len:Int):Int{
            if(untilCheck<=0){
                while(!closed){
                    refresh()
                    if(endMs-playedMs<20000)break
                    try{Thread.sleep(100)}catch(e:InterruptedException){throw java.io.InterruptedIOException()}
                }
                untilCheck=65536
            }
            if(closed)throw java.io.IOException("Playback stopped")
            return super.read(b,off,len).also{untilCheck-=it}
        }
    }
}

internal object SessionFiles {
    private var initialized=false
    @Synchronized fun create(root:File):File{
        val parent=File(root,"streaming")
        parent.mkdirs()
        if(!initialized){
            parent.listFiles()?.filter{it.name.startsWith("cast")}?.forEach{it.deleteRecursively()}
            initialized=true
        }
        return kotlin.io.path.createTempDirectory(parent.toPath(),"cast").toFile()
    }
}
