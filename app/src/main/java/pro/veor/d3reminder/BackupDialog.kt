package pro.veor.d3reminder

import android.content.Context
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.LocalDate

// Only operation progress survives a rotation. Never put passwords in saved state.
internal class BackupOperation : ViewModel() {
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf("")
    var source by mutableStateOf<Uri?>(null)
    private var pending: CharArray? = null

    fun prepare(password: String) {
        clearPassword()
        pending = password.toCharArray()
    }
    private fun clearPassword() {
        pending?.fill(0.toChar())
        pending = null
    }
    override fun onCleared() = clearPassword()

    fun write(c: Context, target: Uri?) {
        val password = pending
        pending = null
        if (target == null || password == null) {
            password?.fill(0.toChar())
            if (target != null) notice = "Создание прервано. Повторите сохранение."
            return
        }
        run(c.applicationContext, target, password, false)
    }

    fun merge(c: Context, password: String) {
        val file = source ?: return
        source = null
        run(c.applicationContext, file, password.toCharArray(), true)
    }

    private fun run(c: Context, uri: Uri, password: CharArray, restoring: Boolean) {
        if (busy) {
            password.fill(0.toChar())
            return
        }
        busy = true
        notice = if (restoring) "Проверка и восстановление…" else "Сохранение и проверка…"
        viewModelScope.launch {
            try {
                notice = withContext(Dispatchers.IO) {
                    require(uri.scheme == "content" && uri.authority !in setOf(c.packageName+".common", c.packageName+".updates"))
                    Backup.recover(c)
                    if (restoring) {
                        val input = c.contentResolver.openInputStream(uri) ?: throw IOException()
                        Backup.restore(c, input, password, Engine.get(c)::commitRestore)
                    } else {
                        writeVerified(c, uri, password)
                        "Копия сохранена и проверена. Для восстановления понадобится пароль."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice = if (restoring) "Не удалось восстановить копию. Проверьте пароль, файл и свободное место."
                    else "Копия не подтверждена. Проверьте доступ и свободное место. Сохраните новый файл."
            } finally {
                password.fill(0.toChar())
                busy = false
            }
        }
    }

    // Some document providers acknowledge a short write. Read back the encrypted
    // file without buffering the archive or exposing its plaintext to the provider.
    private fun writeVerified(c: Context, uri: Uri, password: CharArray) {
        val digest = MessageDigest.getInstance("SHA-256")
        val output = c.contentResolver.openOutputStream(uri, "wt") ?: throw IOException()
        DigestOutputStream(output, digest).use { Backup.export(c, it, password) }
        val expected = digest.digest()
        val input = c.contentResolver.openInputStream(uri) ?: throw IOException()
        input.use {
            val block = ByteArray(65536)
            while (true) {
                val n = it.read(block)
                if (n < 0) break
                check(n > 0)
                digest.update(block, 0, n)
            }
        }
        check(MessageDigest.isEqual(expected, digest.digest()))
    }
}

@Composable
internal fun BackupDialog(close: () -> Unit) {
    val context = LocalContext.current
    val op = remember(context) { ViewModelProvider(context as ComponentActivity)[BackupOperation::class.java] }
    var creating by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        op.write(context, it)
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { op.source = it }
    val restoring = op.source != null
    val entering = creating || restoring
    val dismiss = {
        if (!op.busy) {
            op.notice = ""
            if (entering) {
                creating = false
                op.source = null
                password = ""
                repeat = ""
            } else close()
        }
    }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = dismiss,
        title = { Text("Резервная копия") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (op.notice.isNotEmpty()) Text(op.notice)
                if (!op.busy && !entering) {
                    Text("В зашифрованном файле сохраняются напоминания, настройки, лента с доступными вложениями и её подключение.")
                    Button(onClick = { op.notice = ""; creating = true }, modifier = Modifier.fillMaxWidth()) { Text("Создать копию") }
                    OutlinedButton(onClick = {
                        op.notice = ""
                        try { open.launch(arrayOf("*/*")) }
                        catch (_: Exception) { op.notice = "Не удалось открыть выбор файла." }
                    }, modifier = Modifier.fillMaxWidth()) { Text("Восстановить из файла") }
                }
                if (entering) {
                    Text(if (restoring)
                        "После проверки добавим недостающие записи. Действующие напоминания и привязка сохранятся. Если ленты нет, из копии может восстановиться её подключение. Продолжайте только со своей копией."
                        else "Придумайте пароль от 8 символов. Без него восстановить данные невозможно. Выберите место на устройстве.")
                    @Composable fun field(label: String, value: String, change: (String) -> Unit) {
                        OutlinedTextField(value, change, singleLine = true, label = { Text(label) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = PasswordVisualTransformation())
                    }
                    field("Пароль", password) { password = it }
                    if (creating) field("Повторите пароль", repeat) { repeat = it }
                }
            }
        },
        confirmButton = {
            if (entering) TextButton(enabled = password.length in 8..1024 && password.isNotBlank() && (!creating || password == repeat), onClick = {
                if (restoring) op.merge(context, password) else {
                    op.prepare(password)
                    try { create.launch("Напомни-" + LocalDate.now() + ".napbackup") }
                    catch (_: Exception) {
                        op.write(context, null)
                        op.notice = "Не удалось выбрать место сохранения."
                    }
                }
                creating = false
                password = ""
                repeat = ""
            }) { Text(if (restoring) "Объединить" else "Сохранить") }
            else TextButton(enabled = !op.busy, onClick = dismiss) { Text("Закрыть") }
        },
        dismissButton = { if (entering) TextButton(onClick = dismiss) { Text("Отмена") } }
    )
}
