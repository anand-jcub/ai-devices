package com.aidevices.voicetablet

enum class ScrollDirection {
    DOWN, UP, LEFT, RIGHT, TOP, BOTTOM
}

enum class GlobalTarget {
    HOME, BACK, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, LOCK_SCREEN
}

enum class EditOp {
    CLEAR, SELECT_ALL, COPY, PASTE, CUT, DELETE_LAST_WORD, SUBMIT_ENTER
}

enum class MediaOp {
    PLAY_PAUSE, NEXT, PREVIOUS
}

enum class VolumeOp {
    UP, DOWN, MUTE, UNMUTE
}

sealed class DeviceAction {
    data class Global(val target: GlobalTarget) : DeviceAction()
    data class Scroll(val direction: ScrollDirection, val nodeId: Int? = null) : DeviceAction()
    data class TapText(val label: String) : DeviceAction()
    data class TapNode(val nodeId: Int) : DeviceAction()
    data class TapCoords(val x: Float, val y: Float) : DeviceAction()
    data class LaunchApp(val query: String) : DeviceAction()
    data class LaunchPackage(val packageName: String) : DeviceAction()
    data class OpenSetting(val page: String) : DeviceAction()
    data class TypeText(val text: String, val append: Boolean = true, val nodeId: Int? = null) : DeviceAction()
    data class Edit(val op: EditOp) : DeviceAction()
    data class Media(val op: MediaOp) : DeviceAction()
    data class Volume(val op: VolumeOp) : DeviceAction()
    data class Speak(val text: String) : DeviceAction()
    data class AskConfirm(val prompt: String, val action: DeviceAction) : DeviceAction()
    data class UseAi(val utterance: String) : DeviceAction()
    data object ConfirmPending : DeviceAction()
    data object CancelAll : DeviceAction()
    data object ShowHelp : DeviceAction()
}
