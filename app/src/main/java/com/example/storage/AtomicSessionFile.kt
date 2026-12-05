package com.example.storage

import android.os.Build
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal fun File.replaceAtomically(write: (File) -> Unit) {
  val temporary = File.createTempFile(".apex-", ".partial", absoluteFile.parentFile)
  try {
    write(temporary)
    FileOutputStream(temporary, true).use { it.fd.sync() }
    if (Build.VERSION.SDK_INT in 24..25) {
      Os.rename(temporary.absolutePath, absolutePath)
    } else {
      Files.move(temporary.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
  } finally {
    temporary.delete()
  }
}

internal fun File.writeSessionText(text: String) = replaceAtomically { it.writeText(text) }
