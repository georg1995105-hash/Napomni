package pro.veor.d3reminder

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.*
import kotlin.math.max

internal fun speechChoices(data:Bundle?):List<String> = runCatching {
    data?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().take(5)
        .map { it.trim().take(1024) }.filter { it.isNotBlank() }.distinct()
}.getOrDefault(emptyList())

internal fun voiceRequest(local:Boolean,hints:List<String>):Intent =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE,"ru-RU")
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS,true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS,5)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE,local)
        if(local && Build.VERSION.SDK_INT>=33) {
            val words=listOf("напомни","перенеси","послезавтра","за три дня","через неделю")+
                hints.take(25).map { it.take(80) }
            putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS,ArrayList(words.distinct()))
        }
    }

// Each attempt owns a listener. Cancellation invalidates it before touching the service.
internal class Dictation(private val context:Context) {
    private val handler=Handler(Looper.getMainLooper())
    private var recognizer:SpeechRecognizer?=null
    private var generation=0L
    private var timeout:Runnable?=null
    var listening by mutableStateOf(false)
        private set
    var finishing by mutableStateOf(false)
        private set
    var level by mutableFloatStateOf(0f)
        private set
    var live by mutableStateOf("")
        private set
    var message by mutableStateOf("")
    var offerService by mutableStateOf(false)
        private set
    var denied by mutableStateOf(false)
        private set

    fun permissionDenied() {
        cancel()
        denied=true
        message="Разрешите микрофон для диктовки или введите текст."
    }

    fun cancel() {
        generation++
        timeout?.let { handler.removeCallbacks(it) }
        timeout=null
        val old=recognizer
        recognizer=null
        listening=false
        finishing=false
        level=0f
        live=""
        runCatching { old?.cancel() }
        runCatching { old?.destroy() }
    }

    private fun deadline(listener:RecognitionListener,ms:Long) {
        timeout?.let { handler.removeCallbacks(it) }
        val timer=Runnable { listener.onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) }
        timeout=timer
        handler.postDelayed(timer,ms)
    }

    fun stop() {
        if(!listening || finishing) return
        finishing=true
        timeout?.let {
            handler.removeCallbacks(it)
            handler.postDelayed(it,6000)
        }
        runCatching { recognizer?.stopListening() }
            .onFailure { cancel();message="Повторите фразу." }
    }

    fun start(service:Boolean,hints:List<String>,done:(List<String>)->Unit) {
        val listener=begin(service,done)
        try {
            // Never open a recognizer Activity or silently fall back to a network service.
            val speech=when {
                !service && Build.VERSION.SDK_INT>=31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context) ->
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                service && SpeechRecognizer.isRecognitionAvailable(context) ->
                    SpeechRecognizer.createSpeechRecognizer(context)
                else -> {
                    listener.onError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
                    return
                }
            }
            recognizer=speech
            speech.setRecognitionListener(listener)
            speech.startListening(voiceRequest(!service,hints))
        } catch (_:SecurityException) {
            permissionDenied()
        } catch (_:RuntimeException) {
            listener.onError(SpeechRecognizer.ERROR_CLIENT)
        }
    }

    internal fun begin(service:Boolean,done:(List<String>)->Unit):RecognitionListener {
        cancel()
        val attempt=generation
        denied=false
        offerService=false
        message=""
        listening=true
        val listener=object:RecognitionListener {
            private fun active()=generation==attempt
            override fun onReadyForSpeech(params:Bundle?) {
                if(active() && !finishing) deadline(this,15000)
            }
            override fun onBeginningOfSpeech() {
                if(active() && !finishing) deadline(this,35000)
            }
            override fun onRmsChanged(rmsdB:Float) {
                if(active() && rmsdB.isFinite()) level=max(level*.74f,((rmsdB+2f)/14f).coerceIn(0f,1f))
            }
            override fun onBufferReceived(buffer:ByteArray?) = Unit
            override fun onEvent(eventType:Int,params:Bundle?) = Unit
            override fun onEndOfSpeech() {
                if(!active() || finishing) return
                finishing=true
                deadline(this,6000)
            }
            override fun onPartialResults(partialResults:Bundle?) {
                if(!active()) return
                speechChoices(partialResults).firstOrNull()?.let { live=it }
            }
            override fun onResults(results:Bundle?) {
                if(!active()) return
                val variants=speechChoices(results)
                if(variants.isEmpty()) { onError(SpeechRecognizer.ERROR_NO_MATCH);return }
                cancel()
                done(variants)
            }
            override fun onError(error:Int) {
                if(!active()) return
                val unfinished=live
                cancel()
                if(error==SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    permissionDenied()
                    return
                }
                val missing=error==SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error==SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE || error==SpeechRecognizer.ERROR_CLIENT ||
                    error==SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                offerService=missing && !service && runCatching {
                    SpeechRecognizer.isRecognitionAvailable(context)
                }.getOrDefault(false)
                message=when {
                    unfinished.isNotBlank() -> "Фраза могла оборваться. Проверьте текст."
                    missing && !service -> "На устройстве недоступна русская диктовка без сети."
                    missing -> "Служба диктовки недоступна."
                    error==SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error==SpeechRecognizer.ERROR_AUDIO ->
                        "Микрофон занят. Попробуйте ещё раз."
                    error==SpeechRecognizer.ERROR_NO_MATCH || error==SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                        "Не расслышал. Попробуйте ещё раз."
                    else -> "Не удалось распознать речь. Повторите или введите текст."
                }
                if(unfinished.isNotBlank()) done(listOf(unfinished))
            }
        }
        deadline(listener,10000)
        return listener
    }
}
