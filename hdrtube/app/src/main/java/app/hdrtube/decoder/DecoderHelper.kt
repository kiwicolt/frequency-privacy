package app.hdrtube.decoder

import android.content.Context
import android.os.Build
import android.system.Os
import java.io.File

/**
 * The 64-bit decoder process ("helper").
 *
 * The Shield TV 2019 runs a 32-bit Android userspace on a 64-bit CPU and
 * kernel, so this app (and its decoders) run as 32-bit ARM code. dav1d and
 * ffvp9 are 19-35% faster as 64-bit code on the same cores. The APK therefore
 * also carries a static AArch64 build of the decoders,
 * lib/armeabi-v7a/libhdrdec64.so (an executable, named like a library so the
 * installer extracts it as an executable file), and decoding runs in that
 * process with frames shared through shared memory. See cpp/sdproto.h.
 */
object DecoderHelper {
  private const val FILE = "libhdrdec64.so"

  /** Why the helper isn't used on this device, or null if it can be. */
  fun unavailableReason(context: Context): String? {
    if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty() && is64BitProcess()) {
      return "not needed: the app already runs as 64-bit code"
    }
    val machine = runCatching { Os.uname().machine }.getOrDefault("")
    // A 32-bit process on a 64-bit ARM kernel reports "armv8l"; a 32-bit
    // kernel reports armv7l, which can't run 64-bit code.
    if (machine != "armv8l" && machine != "aarch64") return "the kernel is 32-bit ($machine)"
    if (!File(context.applicationInfo.nativeLibraryDir, FILE).canExecute()) return "not installed with this APK"
    return null
  }

  /** Path to pass as DecoderConfig.helperPath, or null to decode in-process. */
  fun pathIfUseful(context: Context): String? =
    if (unavailableReason(context) == null) File(context.applicationInfo.nativeLibraryDir, FILE).path else null

  private fun is64BitProcess(): Boolean = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty() &&
    (System.getProperty("os.arch") ?: "").let { it.contains("64") }
}
