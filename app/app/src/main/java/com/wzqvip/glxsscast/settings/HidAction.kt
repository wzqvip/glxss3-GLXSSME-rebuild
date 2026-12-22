package com.wzqvip.glxsscast.settings

/**
 * Fn 按键绑定，单击 / 长按各自可配。摄像头开着时用另一套（[CAMERA]，默认单击拍照、长按录像开关），
 * 其余时候用 [GENERAL]。
 */
enum class HidAction(val id: String, val label: String, val short: String = label) {
    NONE("none", "无"),
    SNAPSHOT("snapshot", "拍照"),
    CAST_TOGGLE("cast", "投屏开关", "投屏"),
    RECORD_TOGGLE("record", "录像开关", "录像"),
    FOV_CYCLE("fov", "变焦（切视场）", "视场"),
    RECORD_START("rec_start", "开始录像"),
    RECORD_STOP("rec_stop", "结束录像"),
    PREVIEW_CYCLE("preview", "切换预览模式");

    companion object {
        val GENERAL = listOf(NONE, SNAPSHOT, CAST_TOGGLE, RECORD_TOGGLE, FOV_CYCLE)
        val CAMERA = listOf(SNAPSHOT, RECORD_TOGGLE, RECORD_START, RECORD_STOP, PREVIEW_CYCLE, FOV_CYCLE, NONE)

        fun from(id: String?): HidAction =
            entries.firstOrNull { it.id == id } ?: NONE
    }
}
