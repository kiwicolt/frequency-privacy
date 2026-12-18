package app.hdrtube.render

/**
 * Converts 10-bit 4:2:0 YCbCr (as R16UI textures) to RGB.
 *
 * HDR output: the EGL surface is tagged BT2020_PQ, so the shader writes
 * PQ-encoded BT.2020 R'G'B' untouched for PQ content (bit-exact passthrough
 * apart from the matrix), converts HLG to PQ, and places SDR at 203 nits.
 *
 * SDR output: PQ/HLG are converted to linear light, gamut-mapped to BT.709 and
 * tone-mapped (max-RGB knee + extended Reinhard shoulder) to a 203-nit SDR white.
 */
object Shaders {
  const val VERTEX = """#version 300 es
in vec2 aPos;
in vec2 aTex;
out vec2 vTex;
void main() {
  gl_Position = vec4(aPos, 0.0, 1.0);
  vTex = aTex;
}
"""

  const val FRAGMENT = """#version 300 es
precision highp float;
precision highp int;
precision highp usampler2D;

uniform usampler2D uY;
uniform usampler2D uU;
uniform usampler2D uV;
uniform vec2 uLumaSize;    // visible luma size in pixels
uniform vec2 uChromaSize;  // visible chroma size in pixels
uniform int uTransfer;     // 0 SDR, 1 PQ, 2 HLG
uniform int uHdrOutput;    // 1 = surface is BT2020_PQ
uniform int uFullRange;
uniform int uBt2020;
uniform float uPeakNits;   // content peak for tone mapping
in vec2 vTex;
out vec4 outColor;

const float SDR_WHITE = 203.0;

float fetchLuma(vec2 tc) {
  ivec2 p = clamp(ivec2(tc * uLumaSize), ivec2(0), ivec2(uLumaSize) - 1);
  return float(texelFetch(uY, p, 0).r);
}

vec2 fetchChroma(vec2 tc) {
  vec2 pos = tc * uChromaSize - 0.5;
  vec2 f = fract(pos);
  ivec2 p0 = ivec2(floor(pos));
  ivec2 maxP = ivec2(uChromaSize) - 1;
  ivec2 a = clamp(p0, ivec2(0), maxP);
  ivec2 b = clamp(p0 + ivec2(1, 0), ivec2(0), maxP);
  ivec2 c = clamp(p0 + ivec2(0, 1), ivec2(0), maxP);
  ivec2 d = clamp(p0 + ivec2(1, 1), ivec2(0), maxP);
  vec2 ta = vec2(float(texelFetch(uU, a, 0).r), float(texelFetch(uV, a, 0).r));
  vec2 tb = vec2(float(texelFetch(uU, b, 0).r), float(texelFetch(uV, b, 0).r));
  vec2 tc2 = vec2(float(texelFetch(uU, c, 0).r), float(texelFetch(uV, c, 0).r));
  vec2 td = vec2(float(texelFetch(uU, d, 0).r), float(texelFetch(uV, d, 0).r));
  return mix(mix(ta, tb, f.x), mix(tc2, td, f.x), f.y);
}

// SMPTE ST 2084
const float m1 = 0.1593017578125;
const float m2 = 78.84375;
const float c1 = 0.8359375;
const float c2 = 18.8515625;
const float c3 = 18.6875;

vec3 pqToLinear(vec3 e) { // -> nits / 10000
  vec3 p = pow(max(e, 0.0), vec3(1.0 / m2));
  return pow(max(p - c1, 0.0) / (c2 - c3 * p), vec3(1.0 / m1));
}

vec3 linearToPq(vec3 l) { // l = nits / 10000
  vec3 p = pow(clamp(l, 0.0, 1.0), vec3(m1));
  return pow((c1 + c2 * p) / (1.0 + c3 * p), vec3(m2));
}

// ARIB STD-B67 inverse OETF -> scene linear [0,1]
vec3 hlgToScene(vec3 e) {
  const float a = 0.17883277;
  const float b = 0.28466892;
  const float c = 0.55991073;
  vec3 lo = e * e / 3.0;
  vec3 hi = (exp((e - c) / a) + b) / 12.0;
  return mix(lo, hi, step(vec3(0.5), e));
}

// HLG OOTF for a 1000-nit display (gamma 1.2) -> nits
vec3 hlgToNits(vec3 e) {
  vec3 s = hlgToScene(clamp(e, 0.0, 1.0));
  float ys = dot(s, vec3(0.2627, 0.6780, 0.0593));
  return 1000.0 * pow(max(ys, 1e-6), 0.2) * s;
}

vec3 bt1886ToLinear(vec3 e) { return pow(clamp(e, 0.0, 1.0), vec3(2.4)); }

const mat3 BT2020_TO_709 = mat3(
   1.6605, -0.1246, -0.0182,
  -0.5876,  1.1329, -0.1006,
  -0.0728, -0.0083,  1.1187);
const mat3 BT709_TO_2020 = mat3(
   0.6274, 0.0691, 0.0164,
   0.3293, 0.9195, 0.0880,
   0.0433, 0.0114, 0.8956);

void main() {
  float y = fetchLuma(vTex);
  vec2 uv = fetchChroma(vTex);
  float Y;
  vec2 C;
  if (uFullRange == 1) {
    Y = y / 1023.0;
    C = (uv - 512.0) / 1023.0;
  } else {
    Y = (y - 64.0) / 876.0;
    C = (uv - 512.0) / 896.0;
  }
  vec3 rgb;
  if (uBt2020 == 1) {
    rgb = vec3(Y + 1.4746 * C.y, Y - 0.16455 * C.x - 0.57135 * C.y, Y + 1.8814 * C.x);
  } else {
    rgb = vec3(Y + 1.5748 * C.y, Y - 0.1873 * C.x - 0.4681 * C.y, Y + 1.8556 * C.x);
  }
  rgb = clamp(rgb, 0.0, 1.0);

  if (uHdrOutput == 1) {
    if (uTransfer == 1) {
      outColor = vec4(rgb, 1.0);
    } else if (uTransfer == 2) {
      outColor = vec4(linearToPq(hlgToNits(rgb) / 10000.0), 1.0);
    } else {
      vec3 lin = bt1886ToLinear(rgb);
      if (uBt2020 == 0) lin = BT709_TO_2020 * lin;
      outColor = vec4(linearToPq(lin * SDR_WHITE / 10000.0), 1.0);
    }
    return;
  }

  // SDR output
  if (uTransfer == 0) {
    outColor = vec4(rgb, 1.0);
    return;
  }
  vec3 nits = uTransfer == 1 ? pqToLinear(rgb) * 10000.0 : hlgToNits(rgb);
  vec3 lin = max(BT2020_TO_709 * (nits / SDR_WHITE), 0.0);
  // Max-RGB tone curve: linear up to KNEE (fraction of SDR white), then an
  // extended-Reinhard shoulder squeezing [KNEE, peak] into [KNEE, 1].
  const float KNEE = 0.75;
  float peak = max(uPeakNits / SDR_WHITE, 1.0);
  float m = max(max(lin.r, lin.g), lin.b);
  if (m > KNEE) {
    float e = (m - KNEE) / (1.0 - KNEE);
    float ep = max((peak - KNEE) / (1.0 - KNEE), 1.0);
    float mapped = KNEE + (1.0 - KNEE) * e * (1.0 + e / (ep * ep)) / (1.0 + e);
    lin *= mapped / m;
  }
  outColor = vec4(pow(clamp(lin, 0.0, 1.0), vec3(1.0 / 2.4)), 1.0);
}
"""
}
