package com.briqt.moke.terminal.sftp

import java.io.IOException

/** The remote attachment directory exists but is a link, not a directory, or reachable by other users. */
class UnsafeAttachmentDirectory(val path: String) : IOException("Unsafe attachment directory")
