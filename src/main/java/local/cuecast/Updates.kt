package local.cuecast

import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.widget.Button
import androidx.core.content.FileProvider
import androidx.work.*
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

private const val repo="jacobwisniewski/stremcast"
private const val name="apk-update"
private fun Context.apk()=File(filesDir,"updates/latest.apk")
private fun Context.state()=getSharedPreferences(name,Context.MODE_PRIVATE)
private fun Context.installed()=packageManager.getPackageInfo(packageName,PackageManager.GET_SIGNING_CERTIFICATES)

internal fun validUpdate(ctx:Context,file:File,code:Long):Boolean {
    val info=ctx.packageManager.getPackageArchiveInfo(file.path,PackageManager.GET_SIGNING_CERTIFICATES)?:return false
    val current=ctx.installed()
    val signer=current.signingInfo?.apkContentsSigners?.singleOrNull()?:return false
    return info.packageName==ctx.packageName && info.longVersionCode==code && code>current.longVersionCode &&
        info.signingInfo?.apkContentsSigners?.singleOrNull()==signer
}

private fun fetch(url:String,target:File?,limit:Long):String {
    val c=URL(url).openConnection() as HttpsURLConnection
    c.connectTimeout=15000
    c.readTimeout=30000
    c.setRequestProperty("User-Agent","Stremcast-Android")
    try {
        check(c.responseCode==200)
        return c.inputStream.use { input->
            if(target==null)return@use input.bufferedReader().readText()
            val hash=MessageDigest.getInstance("SHA-256")
            var total=0L
            target.outputStream().use { out->
                val buffer=ByteArray(65536)
                while(true){
                    val count=input.read(buffer)
                    if(count<0)break
                    total+=count
                    check(total<=limit)
                    hash.update(buffer,0,count)
                    out.write(buffer,0,count)
                }
            }
            check(total==limit)
            "sha256:"+hash.digest().joinToString(""){"%02x".format(it)}
        }
    } finally {c.disconnect()}
}

class UpdateWorker(ctx:Context,params:WorkerParameters):Worker(ctx,params){
    override fun doWork():Result=try {
        synchronized(UpdateWorker::class.java){download()}
        Result.success()
    }catch(e:Exception){
        android.util.Log.w("Updates","Check failed: ${e.javaClass.simpleName}")
        if(runAttemptCount<2)Result.retry() else Result.failure()
    }

    private fun download(){
        val ctx=applicationContext
        val prefs=ctx.state()
        val current=ctx.installed().longVersionCode
        val file=ctx.apk()
        if(prefs.getLong("code",0)<=current){
            file.delete()
            prefs.edit().remove("code").remove("version").apply()
        }
        val release=JSONObject(fetch("https://api.github.com/repos/$repo/releases/latest",null,0))
        val version=release.getString("tag_name").removePrefix("v")
        require(version.matches(Regex("0[.]2[.][0-9]+")))
        // Release workflow uses the run number plus three as the Android version code.
        val code=version.substringAfterLast('.').toLong()+3
        if(code<=current || (prefs.getLong("code",0)==code && validUpdate(ctx,file,code)))return
        val assets=release.getJSONArray("assets")
        val asset=(0 until assets.length()).map{assets.getJSONObject(it)}.single{it.getString("name")=="Stremcast-$version.apk"}
        val size=asset.getLong("size")
        require(size in 1..150000000L)
        file.parentFile!!.mkdirs()
        val tmp=File(file.parentFile,"pending.apk")
        try {
            val hash=fetch("https://github.com/$repo/releases/download/v$version/Stremcast-$version.apk",tmp,size)
            check(hash==asset.getString("digest"))
            check(validUpdate(ctx,tmp,code))
            check(tmp.renameTo(file))
            prefs.edit().putString("version",version).putLong("code",code).apply()
        } finally {tmp.delete()}
    }
}

class Updates(private val activity:Main,private val busy:()->Boolean){
    private val prefs=activity.state()
    private val button=Button(activity).apply{isAllCaps=false;visibility=View.GONE}
    private val listener=SharedPreferences.OnSharedPreferenceChangeListener{_,_->refresh()}
    private var awaitingPermission=false
    fun start():Button {
        prefs.registerOnSharedPreferenceChangeListener(listener)
        button.setOnClickListener{install()}
        val constraints=Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresStorageNotLow(true).build()
        val work=PeriodicWorkRequestBuilder<UpdateWorker>(6,TimeUnit.HOURS).setConstraints(constraints).build()
        WorkManager.getInstance(activity).enqueueUniquePeriodicWork(name,ExistingPeriodicWorkPolicy.KEEP,work)
        refresh()
        return button
    }
    fun stop(){prefs.unregisterOnSharedPreferenceChangeListener(listener)}
    fun refresh(){
        val available=prefs.getLong("code",0)>activity.installed().longVersionCode && activity.apk().exists()
        button.visibility=if(available && !busy())View.VISIBLE else View.GONE
        button.text="Install update ${prefs.getString("version","")}"
        if(awaitingPermission){
            awaitingPermission=false
            if(available && !busy() && activity.packageManager.canRequestPackageInstalls())install()
        }
    }
    private fun install(){
        if(busy())return
        if(!activity.packageManager.canRequestPackageInstalls()){
            awaitingPermission=true
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:${activity.packageName}")))
            return
        }
        val file=activity.apk()
        thread {
            val ok=validUpdate(activity,file,prefs.getLong("code",0))
            activity.runOnUiThread{
                if(activity.isDestroyed || activity.isFinishing || busy())return@runOnUiThread
                if(!ok){
                    android.widget.Toast.makeText(activity,"Update verification failed",android.widget.Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val uri=FileProvider.getUriForFile(activity,activity.packageName+".updates",file)
                activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
        }
    }
}
