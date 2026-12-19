package cc.loglevel.dirlock.core

import java.io.IOException

sealed class DirLockException(message: String, cause: Throwable? = null) : IOException(message, cause)

class WrongPasswordException(message: String = "Wrong password", cause: Throwable? = null) :
    DirLockException(message, cause)

class CorruptFileException(message: String, cause: Throwable? = null) : DirLockException(message, cause)

class NotLockedException(message: String = "Folder is not locked") : DirLockException(message)

/** Part of the public API surface from the spec; the operations here resume a locked folder instead of throwing it. */
class AlreadyLockedException(message: String = "Folder is already locked") : DirLockException(message)

class UnsupportedStorageException(message: String, cause: Throwable? = null) : DirLockException(message, cause)

class KeyFileCorruptException(message: String, cause: Throwable? = null) : DirLockException(message, cause)
