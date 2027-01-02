package pro.veor.d3reminder

import android.content.*
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.activity.result.PickVisualMediaRequest
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.Dialog
import androidx.work.WorkManager
import kotlinx.coroutines.*
import java.io.File
import java.time.*
import java.time.format.DateTimeFormatter

private val Base=Color(0xff0f1b2a)
private val CardBg=Color(0xff192a3d)
private val Sky=Color(0xffa8dbff)
private val Secondary=Color(0xffadbed2)
private val Round=RoundedCornerShape(20.dp)

private val Bright=Color(0xfff3f7fc)

@Composable internal fun SectionTabs(feed:Boolean,switch:()->Unit){
    Surface(color=Base,contentColor=Bright){
        Column(Modifier.fillMaxWidth().navigationBarsPadding()){
            HorizontalDivider(color=Color(0xff294056))
            Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=6.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                listOf("Напоминания","Лента").forEachIndexed { index,title ->
                    val active=feed==(index==1)
                    val tint=if(active)Sky else Secondary
                    Column(Modifier.weight(1f).clip(Round)
                        .background(if(active)Color(0xff203b52) else Color.Transparent)
                        .selectable(selected=active,role=androidx.compose.ui.semantics.Role.Tab,onClick={if(!active)switch()})
                        .padding(vertical=7.dp),horizontalAlignment=Alignment.CenterHorizontally){
                        Icon(if(index==0)Icons.Default.Notifications else Icons.Default.List,null,Modifier.size(23.dp),tint=tint)
                        Text(title,color=tint,fontSize=13.sp,lineHeight=18.sp,fontWeight=if(active)FontWeight.Bold else FontWeight.Medium)
                    }
                }
            }
        }
    }
}

class CommonActivity:ComponentActivity(){
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle=androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),navigationBarStyle=androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        val share=if(savedInstanceState==null && intent.action in listOf(Intent.ACTION_SEND,Intent.ACTION_SEND_MULTIPLE))intent else null
        setContent {
            MaterialTheme(colorScheme=darkColorScheme(primary=Sky,background=Base,surface=CardBg)){
                Feed(share,::finish)
            }
        }
    }
}

@Suppress("DEPRECATION")
private fun Intent.files():List<Uri> {
    val result=linkedSetOf<Uri>()
    if(action==Intent.ACTION_SEND_MULTIPLE)getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { result.addAll(it) }
    else getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { result.add(it) }
    clipData?.let { clip->for(i in 0 until clip.itemCount)clip.getItemAt(i).uri?.let { result.add(it) } }
    return result.toList()
}

@Composable private fun Tool(icon:ImageVector,label:String,color:Color=Sky,click:()->Unit){
    IconButton(onClick=click){Icon(icon,label,tint=color)}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun Feed(share:Intent?,close:(()->Unit)?,switch:(()->Unit)?=null){
    val focus=androidx.compose.ui.platform.LocalFocusManager.current
    val c=LocalContext.current
    var recovered by remember { mutableStateOf<Boolean?>(null) }
    var recoveryAttempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(recoveryAttempt) {
        recovered = withContext(Dispatchers.IO) {
            try { Backup.recover(c); true } catch (_:Exception) { false }
        }
    }
    if (recovered != true) {
        if (recovered == false) AlertDialog(
            onDismissRequest={ close?.invoke() ?: switch?.invoke() },
            text={Text("Не удалось завершить восстановление. Проверьте свободное место.")},
            confirmButton={ TextButton(onClick={ recoveryAttempt++ }) { Text("Повторить") } },
            dismissButton={ TextButton(onClick={ close?.invoke() ?: switch?.invoke() }) { Text("Назад") } }
        )
        return
    }
    val store=remember { CommonStore(c) }
    var rows by remember { mutableStateOf(emptyList<CommonItem>()) }
    var selected by remember { mutableStateOf<CommonItem?>(null) }
    var search by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var favorites by rememberSaveable { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var sharedFiles by rememberSaveable { mutableStateOf(arrayListOf<Uri>()) }
    var online by remember { mutableStateOf(CommonAccount.active(c)) }
    var status by remember { mutableStateOf("Обновление…") }
    var busy by remember { mutableStateOf(0) }
    var input by rememberSaveable(stateSaver=TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    var revision by remember { mutableIntStateOf(0) }
    val scope=rememberCoroutineScope()
    val listState=androidx.compose.foundation.lazy.rememberLazyListState()
    fun message(s:String)=Toast.makeText(c,s,Toast.LENGTH_SHORT).show()
    fun task(sync:Boolean=false,block:()->Unit){
        scope.launch {
            busy++
            try {
                withContext(Dispatchers.IO){block()}
                if(sync){
                    favorites=false;query="";listState.scrollToItem(0)
                    CommonAccount.schedule(c)
                }
            }catch(e:CancellationException){throw e}
            catch(e:Exception){message("Не удалось выполнить действие. Проверьте доступ и свободное место.")}
            finally{busy--;revision++}
        }
    }
    fun insert(files:List<Uri>,external:Boolean=false){
        if(files.isEmpty())return
        task(true){
            val failures=files.count { uri->runCatching { store.addUri(uri,external) }.isFailure }
            if(failures>0)android.os.Handler(android.os.Looper.getMainLooper()).post { message("Не удалось добавить файлов: "+failures) }
        }
    }
    fun open(row:CommonItem){
        if (!store.canShow(row)) return
        if (store.local(row) || !online) selected=row
        else if(online && busy==0)scope.launch {
            busy++
            try{
                withContext(Dispatchers.IO){Dav(CommonAccount.read(c)).fetch(row,store)}
                revision++; if (store.canShow(row)) selected=row
            } catch(e:CancellationException){throw e}
            catch(e:Exception){
                if (store.canShow(row)) selected = row
                message("Не удалось загрузить. Повторите при подключении к сети.")
            }
            finally{busy--}
        }else if(!online)message("Подключите хранилище")
    }
    fun copy(s:String){
        c.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Лента",s))
        message("Скопировано")
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){insert(it)}
    var attachments by rememberSaveable { mutableStateOf(false) }
    fun paste(){
        val clip=runCatching { c.getSystemService(ClipboardManager::class.java).primaryClip }.getOrNull()
        if(clip==null || clip.itemCount==0){message("Буфер обмена пуст");return}
        val items=(0 until clip.itemCount).map {clip.getItemAt(it)}
        val values=items.mapNotNull { item->item.text?.toString() ?: item.uri?.takeIf {it.scheme in listOf("http","https")}?.toString() }
        val uris=items.mapNotNull {it.uri?.takeIf {u->u.scheme=="content"}}
        if(values.isEmpty() && uris.isEmpty()){message("В буфере нет текста или вложений");return}
        if(values.isNotEmpty()){
            val v=values.joinToString("\n")
            val start=input.selection.min
            val end=input.selection.max
            if(v.length>100000-input.text.length+end-start){message("Слишком длинный текст");return}
            input=TextFieldValue(input.text.replaceRange(start,end,v),TextRange(start+v.length))
        }
        if(uris.isNotEmpty())sharedFiles=ArrayList((sharedFiles+uris).distinct())
    }
    val gallery=rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()){insert(it)}
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var movie by rememberSaveable { mutableStateOf(false) }
    val captures=File(c.cacheDir,"feed-capture")
    fun captureUri(file:File)=androidx.core.content.FileProvider.getUriForFile(c,c.packageName+".common",file)
    fun finishCapture(ok:Boolean){
        val file=File(captures,pending?:return)
        pending=null
        if(!ok || file.length()==0L){
            file.delete()
            if(ok)message("Камера не сохранила файл")
            return
        }
        task(true){try{store.addUri(captureUri(file))}finally{file.delete()}}
    }
    val photo=rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()){finishCapture(it)}
    val video=rememberLauncherForActivityResult(ActivityResultContracts.CaptureVideo()){finishCapture(it)}
    fun startCapture(){
        try{
            captures.mkdirs()
            val file=File.createTempFile(if(movie)"VID_" else "IMG_",if(movie)".mp4" else ".jpg",captures)
            pending=file.name
            if(movie)video.launch(captureUri(file)) else photo.launch(captureUri(file))
        }catch(e:Exception){finishCapture(false);message("Не удалось открыть камеру")}
    }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){
        if(it)startCapture() else message("Разрешите доступ к камере в настройках приложения")
    }
    fun camera(record:Boolean){
        movie=record
        if(c.checkSelfPermission(android.Manifest.permission.CAMERA)==android.content.pm.PackageManager.PERMISSION_GRANTED)startCapture()
        else permission.launch(android.Manifest.permission.CAMERA)
    }
    if(attachments) ModalBottomSheet(
        onDismissRequest={attachments=false},
        sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),
        containerColor=CardBg, contentColor=Bright,
        shape=RoundedCornerShape(topStart=24.dp,topEnd=24.dp)
    ){
        Column(Modifier.fillMaxWidth().padding(start=12.dp,end=12.dp,bottom=20.dp)){
            Text("Прикрепить",Modifier.padding(start=8.dp,bottom=12.dp),fontSize=18.sp,fontWeight=FontWeight.Bold)
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)){
                listOf("Галерея" to R.drawable.feed_photo,"Камера" to R.drawable.feed_camera,
                    "Видео" to R.drawable.feed_video,"Файлы" to R.drawable.feed_folder).forEachIndexed { index,(title,res)->
                    Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                        .clickable(role=Role.Button){
                            attachments=false
                            try {
                                when(index){
                                    0->gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                                    1->camera(false)
                                    2->camera(true)
                                    3->picker.launch(arrayOf("*/*"))
                                }
                            }catch(e:Exception){message("Нет приложения для этого действия")}
                        }.padding(vertical=6.dp),horizontalAlignment=Alignment.CenterHorizontally){
                        Box(Modifier.size(44.dp).background(Base,RoundedCornerShape(14.dp)),contentAlignment=Alignment.Center){
                            Icon(painterResource(res),null,Modifier.size(22.dp),tint=Sky)
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(title,fontSize=13.sp,lineHeight=17.sp,maxLines=2,textAlign=TextAlign.Center)
                    }
                }
            }
        }
    }
    LaunchedEffect(revision){rows=withContext(Dispatchers.IO){store.rows()}}
    LaunchedEffect(Unit){
        if(share!=null){
            val files=runCatching {share.files()}.getOrDefault(emptyList())
            if(files.isNotEmpty())sharedFiles=ArrayList(files)
            else input=runCatching {share.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.take(100000).orEmpty()}.getOrDefault("").let { TextFieldValue(it,TextRange(it.length)) }
        }
    }
    LaunchedEffect(online){
        if(online){
            val work=WorkManager.getInstance(c)
            work.getWorkInfosForUniqueWorkFlow("common-sync").collect { infos ->
                val deleting = withContext(Dispatchers.IO) { store.pending().isNotEmpty() }
                val requested = CommonAccount.lastRequest(c)
                val latest = infos.firstOrNull { it.id.toString() == requested }
                // APPEND_OR_REPLACE also reports blocked successors and completed
                // ancestors. Only the worker actually executing may show progress.
                val active = infos.firstOrNull { it.state == androidx.work.WorkInfo.State.RUNNING }
                    ?: infos.firstOrNull { it.state == androidx.work.WorkInfo.State.ENQUEUED }
                    ?: latest
                status = syncStatus(deleting, active?.takeUnless { it.state.isFinished }?.runAttemptCount, active?.state)
                revision++
                if (selected?.let { store.removed(it.id) } == true) selected = null
            }
        }
    }
    DisposableEffect(online){
        val life=(c as ComponentActivity).lifecycle
        val observer=androidx.lifecycle.LifecycleEventObserver { _,event->
            if(online && !editing && event==androidx.lifecycle.Lifecycle.Event.ON_RESUME)CommonAccount.schedule(c)
        }
        life.addObserver(observer)
        onDispose {life.removeObserver(observer)}
    }
    val epoch=revision
    val visible=remember(epoch,rows,favorites,query){rows.filter {(!favorites || store.flag("fav"+it.id)) && (it.text+" "+it.name+" "+it.device).contains(query,true)}
    }
    val groups=remember(visible) {
        val sections=mutableListOf<MutableList<CommonItem>>()
        for(x in visible){
            val last=sections.lastOrNull()
            if(x.media && last!=null && last.size<3 && last.first().media &&
                x.device==last.first().device && last.first().time-x.time in 0L..60000L)last.add(x)
            else sections.add(mutableListOf(x))
        }
        sections
    }
    Surface(Modifier.fillMaxSize(),color=Base,contentColor=Bright){
    Column(Modifier.fillMaxSize().imePadding()){
    Box(Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(if(switch==null)WindowInsets.safeDrawing else WindowInsets.safeDrawing.only(WindowInsetsSides.Top+WindowInsetsSides.Horizontal)),contentAlignment=Alignment.TopCenter){
        Column(Modifier.widthIn(max=760.dp).fillMaxSize().padding(horizontal=12.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.fillMaxWidth().padding(vertical=8.dp)){
                if(close!=null)Tool(Icons.Default.ArrowBack,"Назад",Bright,close)
                Column(Modifier.weight(1f).clickable { editing=true }.semantics { contentDescription=if(online)"Мои устройства" else "Подключить устройства" }.padding(vertical=3.dp)){
                    Text("Лента",color=Bright,fontSize=28.sp,lineHeight=34.sp,fontWeight=FontWeight.Bold)
                    Text(if(online)status else "Подключить устройства",color=Sky,fontSize=12.sp,maxLines=2)
                }
                Tool(Icons.Default.Search,"Поиск"){search=!search;query=""}
                Tool(Icons.Default.Star,"Избранное",if(favorites)Sky else Secondary){favorites=!favorites}
                if(online)Tool(Icons.Default.Refresh,"Обновить"){ CommonAccount.schedule(c) }
            }
            if(search)OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),placeholder={Text("Поиск по ленте")},singleLine=true,shape=Round)
            if(busy>0)LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(state=listState,modifier=Modifier.weight(1f).fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp),contentPadding=PaddingValues(vertical=10.dp)){
                if(visible.isEmpty())item{
                    Text(if(favorites || query.isNotEmpty())"Ничего не найдено" else "Добавьте текст, фото, видео или файл",Modifier.padding(20.dp),color=Secondary)
                }
                items(groups,key={it.first().id}){group->
                    val row=group.first()
                    val local=store.local(row)
                    Surface(Modifier.fillMaxWidth(),color=if(row.isText)Color(0xff1a2e45) else CardBg,contentColor=Bright,shape=Round){
                        Column(Modifier.padding(8.dp)){
                            if(group.size>1) {
                                Row(Modifier.fillMaxWidth().height(218.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                    group.take(2).forEachIndexed { index,entry->
                                        Column(Modifier.weight(if(index==0 && group.size==3)1.65f else 1f),verticalArrangement=Arrangement.spacedBy(4.dp)){
                                            val sub=if(index==0)listOf(entry) else group.drop(1)
                                            sub.forEach { child->
                                                Box(Modifier.weight(1f)){
                                                    Thumb(child,store,store.local(child),fill=true){open(child)}
                                                }
                                            }
                                        }
                                    }
                                }
                            }else if(row.media)key(local,row.id){
                                Thumb(row,store,local){open(row)}
                            }
                            if(group.size==1 && (!row.media || (!local && row.thumb.isEmpty())))Row(Modifier.fillMaxWidth().clickable {open(row)}.padding(start=8.dp),verticalAlignment=Alignment.CenterVertically){
                                if(!row.isText)Icon(Icons.Default.List,null,tint=Sky,modifier=Modifier.padding(end=10.dp))
                                Text(if(row.isText)row.text else row.name,Modifier.weight(1f),fontSize=16.sp,maxLines=5,overflow=TextOverflow.Ellipsis)
                                if(row.isText)TextButton(onClick={copy(row.text)}){Text("Копировать")}
                                else Tool(if(local)Icons.Default.KeyboardArrowRight else Icons.Default.KeyboardArrowDown,if(local)"Открыть" else "Загрузить"){open(row)}
                            }
                            Row(Modifier.padding(start=8.dp),verticalAlignment=Alignment.CenterVertically){
                                val whenText=Instant.ofEpochMilli(row.time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd.MM · HH:mm"))
                                val size=if(group.size>1)" · "+group.size+" файла" else if(row.isText)"" else " · "+android.text.format.Formatter.formatShortFileSize(c,row.size)
                                Text(row.device+" · "+whenText+size,Modifier.weight(1f),color=Secondary,fontSize=12.sp,maxLines=2)
                                val saved=remember(epoch,row.id){store.flag("fav"+row.id)}
                                Tool(Icons.Default.Star,"Закрепить",if(saved)Sky else Secondary.copy(alpha=.45f)){task { store.mark("fav"+row.id,!saved) }}
                                Tool(Icons.Default.MoreVert,"Сведения",Secondary){open(row)}
                            }
                        }
                    }
                }
            }
            if(sharedFiles.isNotEmpty())Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Text("Выбрано файлов: "+sharedFiles.size,Modifier.weight(1f))
                Tool(Icons.Default.Close,"Убрать вложения"){sharedFiles=arrayListOf()}
            }
            Row(Modifier.fillMaxWidth().padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically){
                Tool(Icons.Default.Add,"Прикрепить файл"){focus.clearFocus();attachments=true}
                OutlinedTextField(input,{if(it.text.length<=100000)input=it},Modifier.weight(1f),maxLines=4,
                    placeholder={Text("Текст или ссылка",maxLines=1,fontSize=14.sp,overflow=TextOverflow.Ellipsis)},
                    trailingIcon={
                        IconButton(onClick={paste()},modifier=Modifier.size(48.dp)){
                            Icon(painterResource(R.drawable.feed_paste),"Вставить",Modifier.size(20.dp),tint=Sky)
                        }
                    },
                    shape=Round)
                Tool(Icons.Default.Send,"Отправить",if(input.text.isBlank() && sharedFiles.isEmpty())Secondary else Sky){
                    val v=input.text.trim()
                    val ready=busy==0
                    if(ready)focus.clearFocus()
                    if(sharedFiles.isNotEmpty() && ready){
                        insert(sharedFiles,true)
                        sharedFiles=arrayListOf()
                    }
                    if(v.isNotEmpty() && ready)scope.launch {
                        busy++
                        try{
                            withContext(Dispatchers.IO){store.text(v)}
                            if(input.text.trim()==v)input=TextFieldValue()
                            favorites=false;query="";revision++;listState.scrollToItem(0);CommonAccount.schedule(c)
                        }catch(e:Exception){message("Проверьте сохранение текста")}
                        finally{busy--}
                    }
                }
            }
        }
    }
    if(switch!=null)SectionTabs(true,switch)
    }
    }
    selected?.let { row->
        Detail(row,store,{selected=null},{copy(row.text)},{selected=null;task(true) {store.removeEverywhere(row,online)}})
    }
    if(editing)Connection(online){editing=false;online=CommonAccount.active(c)}
}

internal fun preview(file:File,video:Boolean,width:Int):android.graphics.Bitmap? {
    if(video){
        val r=MediaMetadataRetriever()
        return try{
            r.setDataSource(file.path)
            if(android.os.Build.VERSION.SDK_INT>=27)r.getScaledFrameAtTime(0,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,width,width)
            else r.frameAtTime
        }finally{r.release()}
    }
    val opts=BitmapFactory.Options().apply {inJustDecodeBounds=true}
    BitmapFactory.decodeFile(file.path,opts)
    if(opts.outWidth<=0 || opts.outHeight<=0)return null
    opts.inSampleSize=1
    opts.inJustDecodeBounds=false
    while(maxOf(opts.outWidth,opts.outHeight)/opts.inSampleSize>width)opts.inSampleSize*=2
    return BitmapFactory.decodeFile(file.path,opts)
}

@Composable private fun Thumb(row:CommonItem,store:CommonStore,local:Boolean,detail:Boolean=false,fill:Boolean=false,click:()->Unit){
    val img by produceState<ImageBitmap?>(null,row.id,local,detail){
        value=withContext(Dispatchers.IO){runCatching {
            if(local)preview(store.file(row),row.video,if(detail)2048 else 960)?.asImageBitmap()
            else if(row.thumb.isNotEmpty()){
                val raw=android.util.Base64.decode(row.thumb,android.util.Base64.NO_WRAP)
                val opt=BitmapFactory.Options().apply {inJustDecodeBounds=true}
                BitmapFactory.decodeByteArray(raw,0,raw.size,opt)
                require(opt.outWidth in 1..960 && opt.outHeight in 1..960)
                BitmapFactory.decodeByteArray(raw,0,raw.size)?.asImageBitmap()
            }else null
        }.getOrNull()}
    }
    Box(Modifier.fillMaxWidth().then(if(fill)Modifier.fillMaxHeight() else Modifier.height(if(detail)300.dp else 206.dp)).clip(RoundedCornerShape(15.dp)).background(Base).clickable(onClick=click),contentAlignment=Alignment.Center){
        val b=img
        if(b!=null)Image(b,row.name,Modifier.fillMaxSize(),contentScale=if(detail)ContentScale.Fit else ContentScale.Crop)
        else Text(if(local)row.name else "Загрузить",color=Sky)
        if(row.video && (local||b!=null))Icon(Icons.Default.PlayArrow,"Воспроизвести",Modifier.background(Color.Black.copy(.5f),Round).padding(10.dp),tint=Color.White)
    }
}

@Composable private fun Detail(row:CommonItem,store:CommonStore,close:()->Unit,copy:()->Unit,remove:()->Unit){
    val c=LocalContext.current
    fun send(view:Boolean) {
        if (!store.local(row)) return
        try {
            val i=Intent(if(view)Intent.ACTION_VIEW else Intent.ACTION_SEND)
            if(row.isText){
                if(view)i.data=Uri.parse(row.text)
                else i.setType("text/plain").putExtra(Intent.EXTRA_TEXT,row.text)
            }else{
                val uri=store.uri(row)
                if(view)i.setDataAndType(uri,row.mime)
                else i.setType(row.mime).putExtra(Intent.EXTRA_STREAM,uri)
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            c.startActivity(if(view)i else Intent.createChooser(i,"Поделиться"))
        }catch(e:Exception){Toast.makeText(c,"Нет подходящего приложения",Toast.LENGTH_SHORT).show()}
    }
    var deleting by remember { mutableStateOf(false) }
    if(deleting){
        AlertDialog(onDismissRequest={deleting=false},title={Text("Удалить из ленты?")},
            text={Text("Файл или текст исчезнет из ленты и хранилища. Другие устройства удалят копию при синхронизации. Оригинал останется.")},
            confirmButton={TextButton(onClick=remove){Text("Удалить везде")}},
            dismissButton={TextButton(onClick={deleting=false}){Text("Отмена")}})
        return
    }
    Dialog(onDismissRequest=close){
        Surface(shape=Round,color=CardBg,contentColor=Bright){
            Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())){
                Row(verticalAlignment=Alignment.CenterVertically){
                    Text(row.name.ifEmpty {"Текст"},Modifier.weight(1f),maxLines=2,overflow=TextOverflow.Ellipsis)
                    Tool(Icons.Default.Close,"Закрыть"){close()}
                }
                val intact = store.local(row)
                when {
                    !intact -> Text("Локальная копия неполная. Повторите загрузку при подключении к сети.")
                    row.video->AndroidView(factory={ ctx->VideoView(ctx).apply {
                        setMediaController(android.widget.MediaController(ctx))
                        setVideoURI(store.uri(row));start()
                    }},modifier=Modifier.fillMaxWidth().height(260.dp))
                    row.media->Thumb(row,store,true,true){send(true)}
                    row.isText->androidx.compose.foundation.text.selection.SelectionContainer {Text(row.text)}
                }
                if (intact) Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                    if(row.isText)TextButton(onClick=copy){Text("Копировать")}
                    if(!row.isText || row.text.matches(Regex("https?://[^\\s]+")))TextButton(onClick={send(true)}){Text("Открыть")}
                    Tool(Icons.Default.Share,"Поделиться"){send(false)}
                }
                TextButton(onClick={deleting=true}){Text("Удалить везде",color=Color(0xFFFFAAAA))}
            }
        }
    }
}


@Composable private fun Connection(online:Boolean,close:()->Unit){
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var show by remember { mutableStateOf(false) }
    val activationFile=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null)scope.launch{
            working=true
            try{
                code=withContext(Dispatchers.IO){
                    require(uri.scheme=="content")
                    checkNotNull(c.contentResolver.openInputStream(uri)).bufferedReader().use { reader->
                        val chars=CharArray(1025)
                        var size=0
                        while(size<chars.size){
                            val n=reader.read(chars,size,chars.size-size)
                            if(n<0)break
                            size+=n
                        }
                        require(size in 1..1024)
                        String(chars,0,size).trim().also { require(it.startsWith("NAP1|")) }
                    }
                }
                error=""
            }catch(e:CancellationException){throw e}
            catch(e:Exception){error="Выберите текстовый файл активации."}
            finally{working=false}
        }
    }
    val scanner=rememberLauncherForActivityResult(ScanContract()){result->
        val scanned=result.contents?.trim() ?: return@rememberLauncherForActivityResult
        show=false
        if(scanned.length !in 1..1024){
            error="Не удалось прочитать код подключения."
        }else if(!online){
            code=scanned
            error=""
        }else{
            working=true
            scope.launch {
                try{
                    if(withContext(Dispatchers.IO){CommonAccount.sameFeed(c,scanned)}){
                        CommonAccount.schedule(c)
                        Toast.makeText(c,"Код совпал. Обмен запрошен",Toast.LENGTH_SHORT).show()
                        close()
                    }else error="Это QR другой ленты. Текущая лента сохранена."
                }catch(e:CancellationException){throw e}
                catch(e:Exception){error="Не удалось прочитать QR подключения."}
                finally{working=false}
            }
        }
    }
    fun scan(){
        error=""
        show=false
        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setOrientationLocked(false).setBeepEnabled(false).setPrompt("Наведите камеру на QR-код"))
    }
    Dialog(onDismissRequest={if(!working)close()},properties=androidx.compose.ui.window.DialogProperties(
        securePolicy=androidx.compose.ui.window.SecureFlagPolicy.SecureOn)){
        Surface(color=CardBg,contentColor=Bright,shape=Round){
            Column(Modifier.fillMaxWidth().padding(18.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){
                Row(verticalAlignment=Alignment.CenterVertically){
                    Text(if(online)"Мои устройства" else "Подключить устройство",Modifier.weight(1f),fontWeight=FontWeight.Bold,fontSize=18.sp)
                    Tool(Icons.Default.Close,"Закрыть"){if(!working)close()}
                }
                if(online){
                    Text("На одном устройстве покажите QR, на другом отсканируйте его. Код даёт доступ ко всей ленте. Не пересылайте его.")
                    OutlinedButton(enabled=!working,onClick={scan()}){Text("Сканировать QR")}
                    if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
                    if(working)LinearProgressIndicator()
                    if(!show)Button(enabled=!working,onClick={show=true;error=""}){Text("Показать QR")}
                    else{
                        val bitmap by produceState<ImageBitmap?>(null){
                            value=withContext(Dispatchers.IO){
                                runCatching {
                                    val matrix=QRCodeWriter().encode(CommonAccount.deviceCode(c),BarcodeFormat.QR_CODE,640,640)
                                    val pixels=IntArray(640*640){if(matrix[it%640,it/640])android.graphics.Color.BLACK else android.graphics.Color.WHITE}
                                    android.graphics.Bitmap.createBitmap(pixels,640,640,android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
                                }.getOrNull()
                            }
                        }
                        bitmap?.let {Image(it,"QR для второго устройства",Modifier.fillMaxWidth().aspectRatio(1f))}
                    }
                }else{
                    Text("Выберите файл активации или вставьте код. На остальных сканируйте QR с подключённого устройства.",fontSize=14.sp)
                    OutlinedTextField(code,{code=it.trim().take(1024)},label={Text("Код подключения")},maxLines=3,
                        visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation(),enabled=!working)
                    OutlinedButton(enabled=!working,onClick={activationFile.launch(arrayOf("text/plain"))}){Text("Выбрать файл активации")}
                    OutlinedButton(enabled=!working,onClick={scan()}){Text("Сканировать QR")}
                    if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
                    if(working)LinearProgressIndicator()
                    Button(enabled=!working && code.isNotBlank(),onClick={
                        working=true
                        scope.launch{
                            try{
                                val token=code
                                withContext(Dispatchers.IO){CommonAccount.connect(c,token)}
                                close()
                            }catch(e:CancellationException){throw e}
                            catch(e:Exception){error="Проверьте код и интернет. Для второго устройства используйте QR первого."}
                            finally{working=false}
                        }
                    }){Text("Подключить")}
                }
            }
        }
    }
}
