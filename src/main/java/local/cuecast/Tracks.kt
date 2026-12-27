package local.cuecast

import com.antonkarpenko.ffmpegkit.StreamInformation
import java.util.Locale

data class Track(
    val id:Int, val code:String, val name:String, val codec:String,
    val forced:Boolean=false, val sdh:Boolean=false, val default:Boolean=false,
    val commentary:Boolean=false, val description:Boolean=false, val channels:String="", val original:Boolean=false, val dubbed:Boolean=false
){
    val supported get()=codec in setOf("subrip","ass","ssa","webvtt","mov_text","text")
    val language get()=Locale.forLanguageTag(code.replace('_','-'))
    val iso get()=runCatching{language.isO3Language}.getOrDefault(code)
    val role get()=when {
        commentary -> "Commentary"
        forced -> "Forced"
        sdh -> "SDH"
        description -> "Audio description"
        else -> ""
    }
    fun label(cc:Boolean):String {
        val lang=language.displayName.takeUnless{code.isBlank() || code=="und" || it.isBlank()}?:"Track $id"
        val format=when(codec){
            "subrip"->"SRT"
            "mov_text"->"TX3G"
            "hdmv_pgs_subtitle"->"PGS"
            "dvd_subtitle"->"VobSub"
            else->codec.uppercase()
        }
        val parts=mutableListOf(lang)
        if(name.isNotBlank() && !name.equals(lang,true))parts+=name
        if(role.isNotBlank() && !name.contains(role,true))parts+=role
        if(!cc && original)parts+="Original"
        if(!cc && dubbed)parts+="Dubbed"
        if(default && !name.contains("default",true))parts+="Default"
        if(!cc && channels.isNotBlank())parts+=channels
        parts+=format
        if(cc && !supported)parts+="Unavailable"
        return parts.joinToString(" · ")
    }
}
fun StreamInformation.track():Track {
    val flags=allProperties.optJSONObject("disposition")
    fun flag(key:String)=flags?.optInt(key)==1
    val title=tags?.optString("title").orEmpty()
    return Track(index.toInt(),tags?.optString("language").orEmpty(),title,codec.orEmpty(),
        flag("forced") || Regex("(?i)\\bforced\\b").containsMatchIn(title),
        flag("hearing_impaired") || Regex("(?i)\\b(SDH|CC|hearing impaired)\\b").containsMatchIn(title),
        flag("default"),flag("comment") || title.contains("commentary",true),
        flag("visual_impaired"),channelLayout.orEmpty(),flag("original"),flag("dub"))
}
fun trackNames(tracks:List<Track>,cc:Boolean):List<String>{
    val labels=tracks.map{it.label(cc)}
    return labels.mapIndexed{i,label->if(labels.count{it==label}>1)"$label · #${tracks[i].id}" else label}
}
fun chooseCaption(tracks:List<Track>,language:String,role:String):Int? =
    tracks.filter{it.supported}.minWithOrNull(compareBy<Track>(
        {it.iso!=language},{it.commentary},{it.role!=role},{it.forced},{!it.default}
    ))?.id
