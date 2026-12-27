package com.bydmate.app.helper

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

private const val AUTO_VOICE_TAG = "bydmate_helper"

/** External-amp type, read for the log only: the call works with and without the amp (#353). */
internal const val EXT_AMP_TYPE_PROP = "sys.ext.amp.type"

/** The package the firmware compares the passed name with; the uid is not checked. */
private const val STOCK_ASSISTANT_PACKAGE = "com.byd.autovoice"

private const val AUTO_VOICE_METHOD = "setAutoVoiceActiveState"
private val RELATED_METHOD_NAME = Regex("autovoice|duck|voice", RegexOption.IGNORE_CASE)
private const val RELATED_METHODS_MAX_CHARS = 1_500

/** TX_SET_AUTO_VOICE reply: the outcome and the log detail. */
internal class AutoVoiceResult(val outcome: Int, val detail: String)

/**
 * TX_SET_AUTO_VOICE body: calls setAutoVoiceActiveState on the IAudioService proxy [audioService]
 * hands back, looked up by name because it is BYD's hidden addition. Every boolean parameter gets
 * [active] and a String parameter gets "com.byd.autovoice"; an overload with any other parameter
 * type is not called, because its meaning is unknown. When the method is missing or throws, the
 * detail lists the related IAudioService methods. [ampType] only goes into the detail. Nothing is
 * propagated: every command ends in one log line and a reply.
 */
internal fun setAutoVoiceActive(
    active: Boolean,
    ampType: () -> String?,
    audioService: () -> Any,
): AutoVoiceResult {
    val amp = runCatching(ampType).getOrNull() ?: "none"
    val result = runCatching(audioService).fold(
        onSuccess = { callAutoVoice(it, active) },
        onFailure = { e -> AutoVoiceResult(HelperBinderProtocol.AUTO_VOICE_FAILED, "no audio service ${describe(e)}") },
    ).let { AutoVoiceResult(it.outcome, "amp=$amp ${it.detail}") }
    android.util.Log.i(AUTO_VOICE_TAG, "auto voice want=$active ${result.detail} -> ${outcomeName(result.outcome)}")
    return result
}

@Suppress("SpreadOperator") // the parameter list is only known at run time
private fun callAutoVoice(audio: Any, active: Boolean): AutoVoiceResult {
    val method = runCatching { autoVoiceMethod(audio.javaClass) }.getOrNull()
        ?: return AutoVoiceResult(
            HelperBinderProtocol.AUTO_VOICE_UNSUPPORTED,
            "no $AUTO_VOICE_METHOD; ${relatedMethods(audio.javaClass)}",
        )
    val arguments = method.parameterTypes.map<Class<*>, Any> {
        if (it == String::class.java) STOCK_ASSISTANT_PACKAGE else active
    }
    return runCatching { method.invoke(audio, *arguments.toTypedArray()) }.fold(
        onSuccess = { AutoVoiceResult(HelperBinderProtocol.AUTO_VOICE_APPLIED, "$AUTO_VOICE_METHOD($active)") },
        onFailure = { e ->
            AutoVoiceResult(
                HelperBinderProtocol.AUTO_VOICE_FAILED,
                "$AUTO_VOICE_METHOD ${describe(e)}; ${relatedMethods(audio.javaClass)}",
            )
        },
    )
}

/** The known (boolean, boolean, String) form, else the only overload whose meaning is clear. */
private fun autoVoiceMethod(service: Class<*>): Method? {
    val usable = service.methods.filter { it.name == AUTO_VOICE_METHOD && isUnambiguous(it.parameterTypes) }
    val known = listOf<Class<*>?>(Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, String::class.java)
    return usable.firstOrNull { it.parameterTypes.toList() == known } ?: usable.singleOrNull()
}

private fun isUnambiguous(parameters: Array<Class<*>>): Boolean =
    parameters.any { it == Boolean::class.javaPrimitiveType } &&
        parameters.all { it == Boolean::class.javaPrimitiveType || it == String::class.java } &&
        parameters.count { it == String::class.java } <= 1

private fun relatedMethods(service: Class<*>): String = runCatching {
    service.methods
        .filter { RELATED_METHOD_NAME.containsMatchIn(it.name) }
        .map { method -> "${method.name}(${method.parameterTypes.joinToString(",") { it.simpleName }})" }
        .sorted()
        .joinToString(" ")
        .take(RELATED_METHODS_MAX_CHARS)
}.getOrDefault("").let { "related: ${it.ifEmpty { "none" }}" }

/** IAudioService proxy: ServiceManager.getService("audio") through IAudioService.Stub.asInterface. */
internal fun audioServiceProxy(): Any {
    val binder = Class.forName("android.os.ServiceManager")
        .getMethod("getService", String::class.java).invoke(null, "audio") as? android.os.IBinder
        ?: error("audio service null")
    return Class.forName("android.media.IAudioService\$Stub")
        .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
        ?: error("asInterface null")
}

private fun describe(e: Throwable): String =
    ((e as? InvocationTargetException)?.cause ?: e).let { "${it.javaClass.simpleName}: ${it.message}" }

private fun outcomeName(outcome: Int): String = when (outcome) {
    HelperBinderProtocol.AUTO_VOICE_APPLIED -> "applied"
    HelperBinderProtocol.AUTO_VOICE_UNSUPPORTED -> "unsupported"
    else -> "failed"
}
