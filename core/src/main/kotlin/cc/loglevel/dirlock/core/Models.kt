package cc.loglevel.dirlock.core

data class Status(
    val locked: Boolean,
    val encryptedFiles: Int,
    val plainFiles: Int,
    val plainBytes: Long,
    val encryptedBytes: Long,
)

data class Progress(
    val filesDone: Int,
    val filesTotal: Int,
    val bytesDone: Long,
    val bytesTotal: Long,
    val currentName: String?,
)

data class Failure(val path: String, val message: String)

data class Result(val filesProcessed: Int, val failures: List<Failure>, val cancelled: Boolean)
