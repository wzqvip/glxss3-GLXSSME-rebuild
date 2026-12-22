package com.wzqvip.glxsscast.settings

/** Fn 按键绑定（单击/长按各自可配；默认：单击=拍照，长按=投屏开关） */
enum class HidAction(val id: String, val label: String, val short: String = label) {
    NONE("none", "无"),
    SNAPSHOT("snapshot", "拍照(UVC)", "拍照"),
    CAST_TOGGLE("cast", "投屏开关", "投屏"),
    RECORD_TOGGLE("record", "录像开关", "录像"),
    FOV_CYCLE("fov", "切视场", "视场");

    companion object {
        fun from(id: String?): HidAction =
            entries.firstOrNull { it.id == id } ?: NONE
    }
}
