package com.ljs.homecam

/** 运行状态：Service/引擎写，界面轮询读 */
object CamState {
    @Volatile var serviceRunning = false
    @Volatile var recording = false
    /** 当前是否「仅录音频」模式 */
    @Volatile var audioOnly = false
    @Volatile var sessionStartMs = 0L
    @Volatile var cameraLabel = "后置摄像头"
    @Volatile var lastError = ""
    @Volatile var segmentsThisSession = 0
    @Volatile var pendingUploads = 0
    @Volatile var uploadingCount = 0
    /** 上传实时带宽（字节/秒，平滑后） */
    @Volatile var uploadBps = 0L
    @Volatile var uploadedCount = 0
    @Volatile var uploadStatus = ""
    @Volatile var lastSavedName = ""
}
