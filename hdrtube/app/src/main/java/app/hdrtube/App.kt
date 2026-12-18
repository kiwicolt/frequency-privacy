package app.hdrtube

import android.app.Application
import app.hdrtube.net.NewPipeDownloader
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import java.util.Locale

class App : Application() {
  override fun onCreate() {
    super.onCreate()
    val locale = Locale.getDefault()
    NewPipe.init(
      NewPipeDownloader(),
      Localization.fromLocale(locale),
      ContentCountry(locale.country.ifEmpty { "US" }),
    )
  }
}
