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
    NewPipe.init(NewPipeDownloader(), youTubeLocalization(locale), youTubeCountry(locale))
  }

  companion object {
    /**
     * YouTube only accepts its own list of interface languages (`hl`). An
     * unsupported one such as "en-NZ" makes the player endpoint answer "This
     * video is unavailable", so map the device locale onto that list: exact
     * language-region match, else the bare language, else English.
     */
    fun youTubeLocalization(locale: Locale): Localization {
      val supported = NewPipe.getService(0).supportedLocalizations
      val lang = locale.language.ifEmpty { "en" }
      val region = locale.country
      return supported.firstOrNull { it.languageCode == lang && region.isNotEmpty() && it.countryCode == region }
        ?: supported.firstOrNull { it.languageCode == lang && it.countryCode.isNullOrEmpty() }
        ?: supported.firstOrNull { it.languageCode == lang }
        ?: Localization.DEFAULT
    }

    /** The content region (`gl`); YouTube accepts any ISO country here. */
    fun youTubeCountry(locale: Locale): ContentCountry {
      val supported = NewPipe.getService(0).supportedCountries
      return supported.firstOrNull { it.countryCode == locale.country } ?: ContentCountry.DEFAULT
    }
  }
}
