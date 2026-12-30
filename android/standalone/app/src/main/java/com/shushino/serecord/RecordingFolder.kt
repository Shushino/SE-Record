package com.shushino.serecord

import android.content.*
import android.net.Uri
import android.provider.DocumentsContract as Docs
import android.provider.MediaStore.Audio.Media
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.work.*
import com.jemcik.jemrec.recordings.SaveJournal
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

private fun settings(ctx: Context) = ctx.getSharedPreferences("studio",0)
private fun index(ctx: Context) = ctx.getSharedPreferences("folderFiles",0)
private const val KEY = "audioTree"
internal val folderNotice = MutableStateFlow("")

internal fun folderLabel(id: String): String {
    val volume = id.substringBefore(':')
    val folder = id.substringAfter(':',"")
    return (if (volume == "primary") "Phone" else "Storage $volume") + " / " + folder
}

@Composable internal fun FolderSettings() {
    val ctx = LocalContext.current.applicationContext
    val prefs = settings(ctx)
    val scope = rememberCoroutineScope()
    var tree by remember { mutableStateOf(prefs.getString(KEY,null)) }
    var error by remember { mutableStateOf("") }
    val phase by probe.collectAsState()
    val meeting by liveMeeting.collectAsState()
    val idle = phase.phase == Phase.IDLE && meeting == null
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            error = ""
            try {
                withContext(Dispatchers.IO) {
                    require(uri.authority == "com.android.externalstorage.documents")
                    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    ctx.contentResolver.takePersistableUriPermission(uri,flags)
                    val root = Docs.buildDocumentUriUsingTree(uri,Docs.getTreeDocumentId(uri))
                    ctx.contentResolver.query(root,arrayOf(Docs.Document.COLUMN_FLAGS),null,null,null).use {
                        check(it != null && it.moveToFirst() && it.getInt(0) and Docs.Document.FLAG_DIR_SUPPORTS_CREATE != 0)
                    }
                    check(prefs.edit().putString(KEY,uri.toString()).commit())
                }
                tree = uri.toString()
                folderNotice.value = ""
                libraryVersion.value++
            } catch (_: Exception) {
                error = "Choose a writable subfolder on this phone or an inserted SD card."
            }
        }
    }
    CardBody {
        Text("Save location",style=MaterialTheme.typography.titleLarge)
        Text(tree?.let { folderLabel(Docs.getTreeDocumentId(Uri.parse(it))) }
            ?: "Phone • Recordings/SE Record and Music/Recordings/SE Record",color=mint)
        Text("For an SD card, open the folder picker's side menu, choose the card, then select or create a folder. Existing files stay where they are.",color=soft)
        Text("Files finish on the phone first. If the folder is unavailable, the phone copy stays safe.",color=soft)
        Button({ runCatching { picker.launch(tree?.let(Uri::parse)) }.onFailure { error="Folder picker unavailable." } },enabled=idle) {
            Text("Choose folder")
        }
        if(tree!=null) TextButton({
            prefs.edit().remove(KEY).apply()
            tree=null
            error=""
        },enabled=idle) { Text("Use default phone folders") }
        if(error.isNotEmpty()) Text(error,color=coral)
    }
}

// Each job refers to one published MediaStore item. Never scan or import the selected folder.
internal fun queueDestination(ctx:Context,source:Uri) {
    val tree=settings(ctx).getString(KEY,null) ?: return
    val work=OneTimeWorkRequestBuilder<FolderWorker>()
        .setInputData(workDataOf("uri" to source.toString(),"tree" to tree))
        .setBackoffCriteria(BackoffPolicy.LINEAR,15,TimeUnit.SECONDS).build()
    WorkManager.getInstance(ctx).enqueueUniqueWork("folder-$source",ExistingWorkPolicy.KEEP,work)
}

private fun hash(ctx:Context,uri:Uri,checkActive:()->Unit = {}):String {
    val digest=MessageDigest.getInstance("SHA-256")
    requireNotNull(ctx.contentResolver.openInputStream(uri)).use { input ->
        val block=ByteArray(65536)
        while(true){
            checkActive()
            val n=input.read(block)
            if(n<0)break
            digest.update(block,0,n)
        }
    }
    return android.util.Base64.encodeToString(digest.digest(),android.util.Base64.NO_WRAP)
}

internal fun folderEntries(ctx:Context):List<Entry> {
    var missing=false
    val files=index(ctx).all.mapNotNull { (uri,data) ->
        runCatching {
            val json=JSONObject(data as String)
            val target=Uri.parse(uri)
            ctx.contentResolver.query(target,arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE),null,null,null).use {
                check(it!=null && it.moveToFirst() && it.getString(0)==json.getString("file") && it.getLong(1)==json.getLong("bytes"))
            }
            Entry(target,json.getString("name"),json.getLong("ms"),json.getLong("bytes"),json.getLong("date"),json.getString("folder"))
        }.onFailure {missing=true}.getOrNull()
    }
    if(missing) folderNotice.value="Some saved files are unavailable. Check your SD card or reselect the folder."
    else if(folderNotice.value.startsWith("Some saved files"))folderNotice.value=""
    return files
}

internal fun folderOwned(ctx:Context,item:Entry):Boolean {
    val data=index(ctx).getString(item.uri.toString(),null) ?: return false
    return JSONObject(data).getString("hash")==hash(ctx,item.uri)
}

internal fun deleteEntry(ctx:Context,item:Entry):Boolean {
    if(!owned(ctx,item))return false
    if(!Docs.isDocumentUri(ctx,item.uri))return ctx.contentResolver.delete(item.uri,null,null)==1
    if(!Docs.deleteDocument(ctx.contentResolver,item.uri))return false
    index(ctx).edit().remove(item.uri.toString()).apply()
    return true
}

private class BusyFolder:Exception()

class FolderWorker(ctx:Context,params:WorkerParameters):Worker(ctx,params) {
    private val ctx=applicationContext
    private val resolver=ctx.contentResolver
    private fun available(){ if(isStopped || capturing())throw BusyFolder() }

    override fun doWork():Result {
        val src=Uri.parse(inputData.getString("uri") ?: return Result.failure())
        val tree=Uri.parse(inputData.getString("tree") ?: return Result.failure())
        if(tree.authority!="com.android.externalstorage.documents" || src.authority!="media")return Result.failure()
        var incomplete:Uri?=null
        try {
            available()
            if(SaveJournal.all(ctx).any { j->j is SaveJournal.Publishing && j.parts.any { it.place.uri==src } } ||
                jobs(ctx).any { runCatching { val p=Part(it); p.original==src || (p.location.exists() && p.location.readText()==src.toString()) }.getOrDefault(false) })
                return Result.retry()
            val cols=arrayOf(Media.DISPLAY_NAME,Media.DURATION,Media.SIZE,Media.DATE_ADDED,Media.RELATIVE_PATH,Media.OWNER_PACKAGE_NAME,Media.IS_PENDING)
            val item=resolver.query(src,cols,null,null,null)?.use {
                if(!it.moveToFirst() || it.getString(5)!=ctx.packageName || it.getInt(6)!=0)return Result.success()
                Entry(src,it.getString(0),it.getLong(1),it.getLong(2),it.getLong(3)*1000,it.getString(4))
            } ?: return Result.success()
            if(item.bytes<=0 || item.folder !in listOf(AUDIO_PATH,"Music/SE Record/Meet/","Recordings/SE Record/"))return Result.success()
            if(Docs.getTreeDocumentId(tree)=="primary:"+item.folder.trimEnd('/'))return Result.success()
            val root=Docs.buildDocumentUriUsingTree(tree,Docs.getTreeDocumentId(tree))
            val dst=requireNotNull(Docs.createDocument(resolver,root,requireNotNull(resolver.getType(src)),item.name))
            incomplete=dst
            requireNotNull(resolver.openOutputStream(dst,"w")).use { out ->
                requireNotNull(resolver.openInputStream(src)).use { input ->
                    val block=ByteArray(65536)
                    while(true){
                        available()
                        val n=input.read(block)
                        if(n<0)break
                        out.write(block,0,n)
                    }
                }
            }
            val digest=hash(ctx,dst,::available)
            check(digest==hash(ctx,src,::available))
            val name=resolver.query(dst,arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE),null,null,null).use {
                check(it!=null && it.moveToFirst() && it.getLong(1)==item.bytes)
                it.getString(0)
            }
            val data=JSONObject().put("file",name).put("hash",digest).put("name",item.name).put("ms",item.ms)
                .put("date",item.date).put("folder",item.folder).put("bytes",item.bytes)
            check(index(ctx).edit().putString(dst.toString(),data.toString()).commit())
            incomplete=null
            check(owned(ctx,item) && resolver.delete(src,null,null)==1)
            val last=ctx.getSharedPreferences("last",0)
            if(last.getString("uri",null)==src.toString())last.edit().putString("uri",dst.toString()).apply()
        } catch(_:BusyFolder){
            return Result.retry()
        } catch(_:Exception){
            folderNotice.value="Could not finish saving to the chosen folder. Check the phone copy in Library."
        } finally {
            incomplete?.let { runCatching { Docs.deleteDocument(resolver,it) } }
            libraryVersion.value++
        }
        return Result.success()
    }
}
