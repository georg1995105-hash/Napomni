package pro.veor.d3reminder

import android.content.*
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.work.WorkManager
import kotlinx.coroutines.*
import java.io.File
import java.time.*
import java.time.format.DateTimeFormatter

private val Base=Color(0xff0e151f)
private val CardBg=Color(0xff1b2635)
private val Sky=Color(0xff90ceff)
private val Secondary=Color(0xffadbed2)
private val Round=RoundedCornerShape(20.dp)

@Composable internal fun CommonEntry(open:()->Unit){
    Surface(onClick=open,shape=Round,color=CardBg,modifier=Modifier.fillMaxWidth()){
        Row(Modifier.padding(16.dp),verticalAlignment=Alignment.CenterVertically){
            Icon(Icons.Default.List,null,tint=Sky)
            Text("Общее",Modifier.weight(1f).padding(start=12.dp),fontWeight=FontWeight.Bold,color=Color.White)
            Icon(Icons.Default.KeyboardArrowRight,null,tint=Secondary)
        }
    }
}

class CommonActivity:ComponentActivity(){
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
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

@Composable private fun Feed(share:Intent?,close:()->Unit){
    val c=LocalContext.current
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
    var input by rememberSaveable { mutableStateOf("") }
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
        if(row.isText || store.file(row).isFile)selected=row
        else if(online && busy==0)scope.launch {
            busy++
            try{
                withContext(Dispatchers.IO){Dav(CommonAccount.read(c)).fetch(row,store)}
                revision++;selected=row
            } catch(e:CancellationException){throw e}
            catch(e:Exception){message("Не удалось загрузить. Повторите при подключении к сети.")}
            finally{busy--}
        }else if(!online)message("Подключите хранилище")
    }
    fun copy(s:String){
        c.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Общее",s))
        message("Скопировано")
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){insert(it)}
    LaunchedEffect(revision){rows=withContext(Dispatchers.IO){store.rows()}}
    LaunchedEffect(Unit){
        if(share!=null){
            val files=runCatching {share.files()}.getOrDefault(emptyList())
            if(files.isNotEmpty())sharedFiles=ArrayList(files)
            else input=runCatching {share.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.take(100000).orEmpty()}.getOrDefault("")
        }
    }
    LaunchedEffect(online){
        if(online){
            val work=WorkManager.getInstance(c)
            var seen=""
            while(isActive){
                val infos=withContext(Dispatchers.IO){work.getWorkInfosForUniqueWork("common-sync").get()}
                val current=infos.firstOrNull{!it.state.isFinished}
                val signature=infos.joinToString { it.id.toString()+it.state }
                if(signature!=seen){revision++;seen=signature}
                status=when{
                    current!=null && current.runAttemptCount>0 -> "Нет связи · повторим позже"
                    current!=null -> "Синхронизация…"
                    infos.any{it.state==androidx.work.WorkInfo.State.FAILED} -> "Ошибка синхронизации"
                    else -> "Общее хранилище"
                }
                delay(2000)
            }
        }
    }
    DisposableEffect(online){
        val life=(c as ComponentActivity).lifecycle
        val observer=androidx.lifecycle.LifecycleEventObserver { _,event->
            if(online && event==androidx.lifecycle.Lifecycle.Event.ON_RESUME)CommonAccount.schedule(c)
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
    Box(Modifier.fillMaxSize().background(Base).safeDrawingPadding().imePadding(),contentAlignment=Alignment.TopCenter){
        Column(Modifier.widthIn(max=760.dp).fillMaxSize().padding(horizontal=12.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.fillMaxWidth().padding(vertical=8.dp)){
                Tool(Icons.Default.ArrowBack,"Назад",Color.White,close)
                Column(Modifier.weight(1f).clickable { editing=true }.padding(vertical=3.dp)){
                    Text("Общее",fontSize=25.sp,fontWeight=FontWeight.Bold)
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
                    val local=row.isText||store.file(row).isFile
                    Surface(Modifier.fillMaxWidth(),color=if(row.isText)Color(0xff1a2e45) else CardBg,shape=Round){
                        Column(Modifier.padding(8.dp)){
                            if(group.size>1) {
                                Row(Modifier.fillMaxWidth().height(218.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                    group.take(2).forEachIndexed { index,entry->
                                        Column(Modifier.weight(if(index==0 && group.size==3)1.65f else 1f),verticalArrangement=Arrangement.spacedBy(4.dp)){
                                            val sub=if(index==0)listOf(entry) else group.drop(1)
                                            sub.forEach { child->
                                                Box(Modifier.weight(1f)){
                                                    Thumb(child,store,store.file(child).isFile,fill=true){open(child)}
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
                                Tool(Icons.Default.Star,"Закрепить",if(saved)Sky else Secondary.copy(alpha=.45f)){store.mark("fav"+row.id,!saved);revision++}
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
                Tool(Icons.Default.Add,"Прикрепить файл"){picker.launch(arrayOf("*/*"))}
                OutlinedTextField(input,{if(it.length<=100000)input=it},Modifier.weight(1f),maxLines=4,placeholder={Text("Текст или ссылка",maxLines=1,fontSize=14.sp)},shape=Round)
                Tool(Icons.Default.Send,"Отправить",if(input.isBlank() && sharedFiles.isEmpty())Secondary else Sky){
                    val v=input.trim()
                    val ready=busy==0
                    if(sharedFiles.isNotEmpty() && ready){
                        insert(sharedFiles,true)
                        sharedFiles=arrayListOf()
                    }
                    if(v.isNotEmpty() && ready)scope.launch {
                        busy++
                        try{
                            withContext(Dispatchers.IO){store.text(v)}
                            if(input.trim()==v)input=""
                            favorites=false;query="";revision++;listState.scrollToItem(0);CommonAccount.schedule(c)
                        }catch(e:Exception){message("Проверьте сохранение текста")}
                        finally{busy--}
                    }
                }
            }
        }
    }
    selected?.let { row->
        Detail(row,store,{selected=null},{copy(row.text)},{selected=null;task {store.hide(row)}})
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
    Dialog(onDismissRequest=close){
        Surface(shape=Round,color=CardBg){
            Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())){
                Row(verticalAlignment=Alignment.CenterVertically){
                    Text(row.name.ifEmpty {"Текст"},Modifier.weight(1f),maxLines=2,overflow=TextOverflow.Ellipsis)
                    Tool(Icons.Default.Close,"Закрыть"){close()}
                }
                when {
                    row.video->AndroidView(factory={ ctx->VideoView(ctx).apply {
                        setMediaController(android.widget.MediaController(ctx))
                        setVideoURI(store.uri(row));start()
                    }},modifier=Modifier.fillMaxWidth().height(260.dp))
                    row.media->Thumb(row,store,true,true){send(true)}
                    row.isText->androidx.compose.foundation.text.selection.SelectionContainer {Text(row.text)}
                }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                    if(row.isText)TextButton(onClick=copy){Text("Копировать")}
                    if(!row.isText || row.text.matches(Regex("https?://[^\\s]+")))TextButton(onClick={send(true)}){Text("Открыть")}
                    Tool(Icons.Default.Share,"Поделиться"){send(false)}
                }
                TextButton(onClick=remove){Text("Скрыть на этом устройстве",color=Secondary)}
            }
        }
    }
}

@Composable private fun Connection(online:Boolean,close:()->Unit){
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var login by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var err by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest={if(!working)close()},title={Text("Общая лента")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            if(online)Text("Подключено через WebDAV. При отключении локальные файлы останутся на устройстве.")
            else{
                Text("Выберите отдельную папку WebDAV. Содержимое ленты будет загружено в неё в зашифрованном виде. На втором устройстве укажите ту же папку и ключ.",fontSize=14.sp)
                OutlinedTextField(url,{url=it},label={Text("HTTPS-адрес папки")},singleLine=true)
                OutlinedTextField(login,{login=it},label={Text("Логин")},singleLine=true)
                OutlinedTextField(pass,{pass=it},label={Text("Пароль приложения")},singleLine=true,visualTransformation=PasswordVisualTransformation())
                OutlinedTextField(secret,{secret=it},label={Text("Ключ ленты")},maxLines=3)
                TextButton(onClick={secret=CommonAccount.randomKey()}){Text("Создать ключ для первой установки")}
                Text("Сохраните ключ в безопасном месте до подключения.",fontSize=12.sp)
                if(err.isNotEmpty())Text(err,color=MaterialTheme.colorScheme.error)
                if(working)LinearProgressIndicator()
            }
        }
    },confirmButton={
        TextButton(enabled=!working,onClick={
            if(online){CommonAccount.clear(c);close()}
            else scope.launch {
                working=true
                try{
                    val cfg=org.json.JSONObject().put("url",url.trim()).put("user",login.trim()).put("password",pass).put("key",secret.trim())
                    withContext(Dispatchers.IO){
                        Dav(cfg).list()
                        CommonAccount.save(c,cfg.getString("url"),cfg.getString("user"),cfg.getString("password"),cfg.getString("key"))
                    }
                    close()
                } catch(e:Exception){err="Проверьте адрес папки, доступ и ключ"}
                finally{working=false}
            }
        }){Text(if(online)"Отключить" else "Подключить")}
    },dismissButton={TextButton(enabled=!working,onClick=close){Text("Закрыть")}})
}
