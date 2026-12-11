package io.lynativekit.core

import org.json.JSONObject

/**
 * The names the app's JS and the host agree on: native module names, their method names, global event names,
 * iOS Sparkling method names and node ids. Keys are the neutral codes of `host-names.json`
 * (`module.notify`, `event.back`, ...); values are what this host actually registers.
 *
 * Only module names and event names change anything on Android: a `@LynxMethod` is exposed under its Kotlin
 * function name, so the method entries (`notify.show`, ...) must keep their default values in any
 * custom table. The table is still parsed whole so one JSON file serves the JS build and both hosts.
 */
class HostNames private constructor(private val table: Map<String, String>) {
    /** The name for [code]; falls back to the default table, then to the code itself. */
    operator fun get(code: String): String = table[code]?.takeIf { it.isNotEmpty() } ?: DEFAULTS[code] ?: code

    /** Module name registered with Lynx for plugin [plugin] (`notify`, `call`, ...). */
    fun module(plugin: String): String = get("module.$plugin")

    /** Global event name for [event] (`back`, `notifyOpen`, ...). */
    fun event(event: String): String = get("event.$event")

    /** A copy with [overrides] applied on top. */
    fun with(overrides: Map<String, String>): HostNames = HostNames(table + overrides)

    fun asMap(): Map<String, String> = DEFAULTS + table

    companion object {
        /** The neutral defaults, identical to `host-names.example.json`. */
        val DEFAULTS: Map<String, String> = linkedMapOf(
            "module.notify" to "HostNotify",
            "notify.show" to "show",
            "notify.clear" to "clear",
            "notify.clearAll" to "clearAll",
            "notify.playCue" to "playCue",
            "notify.keepAlive" to "keepAlive",
            "notify.permissionState" to "permissionState",
            "notify.requestPermission" to "requestPermission",
            "notify.openSettings" to "openSettings",
            "notify.takeLaunchPayload" to "takeLaunchPayload",
            "notify.registerRemote" to "registerRemote",
            "notify.remoteToken" to "remoteToken",
            "notify.takeRemoteMessages" to "takeRemoteMessages",
            "module.call" to "HostCall",
            "call.initialize" to "initialize",
            "call.configureVideo" to "configureVideo",
            "call.join" to "join",
            "call.leave" to "leave",
            "call.enableMicrophone" to "enableMicrophone",
            "call.setSpeakerphone" to "setSpeakerphone",
            "call.enableCamera" to "enableCamera",
            "call.switchCamera" to "switchCamera",
            "call.renewToken" to "renewToken",
            "call.setCallAlert" to "setCallAlert",
            "module.media" to "HostMedia",
            "media.pickVisualMedia" to "pickVisualMedia",
            "media.selectVisualMedia" to "selectVisualMedia",
            "media.prepareVisualMedia" to "prepareVisualMedia",
            "media.pickDocuments" to "pickDocuments",
            "media.captureCamera" to "captureCamera",
            "media.saveImage" to "saveImage",
            "media.shareImage" to "shareImage",
            "media.shareText" to "shareText",
            "media.openFile" to "openFile",
            "media.writeImageFile" to "writeImageFile",
            "media.clearImageFiles" to "clearImageFiles",
            "module.scan" to "HostScan",
            "scan.cameraPermission" to "cameraPermission",
            "scan.requestCamera" to "requestCamera",
            "scan.canFlash" to "canFlash",
            "scan.setFlash" to "setFlash",
            "scan.openSettings" to "openSettings",
            "scan.pickQrFromAlbum" to "pickQrFromAlbum",
            "module.exit" to "HostExit",
            "exit.exit" to "exit",
            "exit.backResult" to "backResult",
            "exit.reloadPage" to "reloadPage",
            "exit.play" to "play",
            "module.statusBar" to "HostStatusBar",
            "statusBar.setStyle" to "setStyle",
            "statusBar.setNavigationStyle" to "setNavigationStyle",
            "statusBar.setStartupFullscreen" to "setStartupFullscreen",
            "module.resPack" to "HostResPack",
            "resPack.download" to "download",
            "resPack.downloadPack" to "downloadPack",
            "resPack.downloadPackDeflated" to "downloadPackDeflated",
            "resPack.seal" to "seal",
            "resPack.setActive" to "setActive",
            "resPack.prune" to "prune",
            "module.locate" to "HostLocate",
            "locate.permissionState" to "permissionState",
            "locate.requestPermission" to "requestPermission",
            "locate.current" to "current",
            "locate.openSettings" to "openSettings",
            "event.back" to "hostBack",
            "event.notifyOpen" to "hostNotifyOpen",
            "event.netChanged" to "hostNetChanged",
            "event.scanCode" to "hostScanCode",
            "event.resPackProgress" to "hostResPackProgress",
            "event.rtc" to "hostRtc",
            "event.remoteToken" to "hostRemoteToken",
            "event.remoteTokenError" to "hostRemoteTokenError",
            "event.remoteMessage" to "hostRemoteMessage",
            "method.pickAlbum" to "host.pickAlbum",
            "method.saveImage" to "host.saveImage",
            "method.shareImage" to "host.shareImage",
            "method.shareFile" to "host.shareFile",
            "method.openFile" to "host.openFile",
            "method.decodeVoice" to "host.decodeVoice",
            "method.writeImageFile" to "host.writeImageFile",
            "method.clearImageFiles" to "host.clearImageFiles",
            "node.imeCloser" to "host-ime-closer",
        )

        @JvmStatic
        fun defaults(): HostNames = HostNames(emptyMap())

        /** Parses a `host-names.json` style object (string values only; other entries such as comments are ignored). */
        @JvmStatic
        fun fromJson(json: String): HostNames {
            val obj = JSONObject(json)
            val map = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = obj.opt(key)
                if (value is String && value.isNotEmpty()) map[key] = value
            }
            return HostNames(map)
        }

        @JvmStatic
        fun of(overrides: Map<String, String>): HostNames = HostNames(overrides)
    }
}
