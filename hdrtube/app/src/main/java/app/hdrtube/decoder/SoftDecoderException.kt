package app.hdrtube.decoder

import androidx.media3.decoder.DecoderException

class SoftDecoderException(message: String, cause: Throwable? = null) :
  DecoderException(message, cause)
