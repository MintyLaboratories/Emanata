package minty.emanata.ai

/**
 * GLSL ES 3.10 fragment shaders of Emanata Quick Descreen ([DescreenPlan] lists the passes and
 * their uniforms). Each pass draws one triangle over its output, as [VERTEX] places it; pixels
 * are addressed with texelFetch, clamped to the tile (the prototype's "nearest" edges), except
 * where a pass reads between pixels (bilinear, clamped by the sampler). Flags are bit sets in R8
 * textures; reaches (horizontal distance to the nearest set pixel, for disc morphology) are
 * whole numbers in 8-bit channels, [FAR] where none is within reach.
 */
internal object DescreenShaders {
    /** A reach past every disc's: no set pixel within it. */
    const val FAR = 250

    /** A triangle over the whole output, from the vertex index alone. */
    const val VERTEX = """#version 310 es
void main() {
  vec2 p = vec2(float((gl_VertexID & 1) << 2), float((gl_VertexID & 2) << 1));
  gl_Position = vec4(p - 1.0, 0.0, 1.0);
}
"""

    private const val COMMON = """#version 310 es
precision highp float;
precision highp int;
precision highp sampler2D;
uniform ivec2 uSize;
uniform ivec4 uPage;
const float PI = 3.14159265358979;
const float FAR = 250.0;
float ss(float a, float b, float x) { float t = clamp((x - a) / (b - a), 0.0, 1.0); return t * t * (3.0 - 2.0 * t); }
ivec2 cl(ivec2 p) { return clamp(p, ivec2(0), uSize - 1); }
bool inPage(ivec2 p) { return p.x >= uPage.x && p.y >= uPage.y && p.x < uPage.z && p.y < uPage.w; }
float lumaK(sampler2D s, ivec2 p) { return 1.0 - dot(texelFetch(s, cl(p), 0).rgb, vec3(0.299, 0.587, 0.114)); }
uint bitsAt(sampler2D s, ivec2 p) { return uint(texelFetch(s, cl(p), 0).r * 255.0 + 0.5); }
bool has(uint b, uint f) { return (b & f) != 0u; }
float reachAt(sampler2D s, ivec2 p, int c) { return floor(texelFetch(s, cl(p), 0)[c] * 255.0 + 0.5); }
float toLinear(float y) { return y <= 0.04045 ? y / 12.92 : pow((clamp(y, 0.0, 1.0) + 0.055) / 1.055, 2.4); }
float toSrgb(float v) { v = clamp(v, 0.0, 1.0); return v <= 0.0031308 ? 12.92 * v : 1.055 * pow(v, 1.0 / 2.4) - 0.055; }
float lightAt(sampler2D s, ivec2 p) { return toLinear(dot(texelFetch(s, cl(p), 0).rgb, vec3(0.299, 0.587, 0.114))); }
#define WT(A, i) A[(i) >> 2][(i) & 3]
vec4 maskOf(float bits) { int m = int(bits); return vec4(float(m & 1), float((m >> 1) & 1), float((m >> 2) & 1), float((m >> 3) & 1)); }
#define PAIR(A, j) (((j) & 1) == 0 ? A[(j) >> 1].xy : A[(j) >> 1].zw)
const vec2 DIR16[8] = vec2[8](vec2(1.0, 0.0), vec2(0.9238795, 0.3826834), vec2(0.7071068, 0.7071068), vec2(0.3826834, 0.9238795),
  vec2(0.0, 1.0), vec2(-0.3826834, 0.9238795), vec2(-0.7071068, 0.7071068), vec2(-0.9238795, 0.3826834));
const vec2 DIR8[8] = vec2[8](vec2(1.0, 0.0), vec2(0.7071068, 0.7071068), vec2(0.0, 1.0), vec2(-0.7071068, 0.7071068),
  vec2(-1.0, 0.0), vec2(-0.7071068, -0.7071068), vec2(0.0, -1.0), vec2(0.7071068, -0.7071068));
"""

    /** K = 1 - luma, once per tile. */
    private const val LUMA = """
uniform sampler2D uSrc;
out vec4 oK;
void main() {
  oK = vec4(lumaK(uSrc, ivec2(gl_FragCoord.xy)), 0.0, 0.0, 0.0);
}
"""

    /** Grayscale erosion of K along each direction's segment ([DescreenPlan.segment]), its taps read in 2 x 2 gathers ([DescreenPlan.gathers]). */
    private const val ERODE = """
uniform sampler2D uK;
uniform vec4 uGather[96];
uniform int uGatherCount[8];
uniform int uDirs;
layout(location = 0) out vec4 o0;
layout(location = 1) out vec4 o1;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec2 size = vec2(uSize);
  vec4 a = vec4(0.0), b = vec4(0.0);
  for (int d = 0; d < uDirs; d++) {
    float m = 2.0;
    for (int j = 0; j < uGatherCount[d]; j++) {
      vec4 g = uGather[d * 12 + j];
      vec4 t = mix(vec4(2.0), textureGather(uK, (vec2(p) + g.xy + 1.0) / size, 0), maskOf(g.z));
      m = min(m, min(min(t.x, t.y), min(t.z, t.w)));
    }
    if (d < 4) a[d] = m; else b[d - 4] = m;
  }
  o0 = a;
  o1 = b;
}
"""

    /** Dilation by the same segments reflected (the openings), their largest, and the line mask M; K passed on beside it. */
    private const val DILATE = """
uniform sampler2D uK;
uniform sampler2D uE0;
uniform sampler2D uE1;
uniform vec4 uGather[96];
uniform int uGatherCount[8];
uniform int uDirs;
out vec4 oM;
vec4 gatherE(int d, vec2 uv) {
  if (d == 0) return textureGather(uE0, uv, 0);
  if (d == 1) return textureGather(uE0, uv, 1);
  if (d == 2) return textureGather(uE0, uv, 2);
  if (d == 3) return textureGather(uE0, uv, 3);
  if (d == 4) return textureGather(uE1, uv, 0);
  if (d == 5) return textureGather(uE1, uv, 1);
  if (d == 6) return textureGather(uE1, uv, 2);
  return textureGather(uE1, uv, 3);
}
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec2 size = vec2(uSize);
  float line = 0.0;
  for (int d = 0; d < uDirs; d++) {
    for (int j = 0; j < uGatherCount[d]; j++) {
      vec4 g = uGather[d * 12 + j];
      vec4 t = mix(vec4(-1.0), gatherE(d, (vec2(p) + g.xy + 1.0) / size), maskOf(g.z));
      line = max(line, max(max(t.x, t.y), max(t.z, t.w)));
    }
  }
  oM = vec4(ss(0.3, 0.7, line), texelFetch(uK, p, 0).r, 0.0, 0.0);
}
"""

    /**
     * Demodulation at the lattice's two fundamentals and the horizontal Gaussian, every [uStep]-th
     * column: (wK cos, wK sin) at f1 and f2, the same of plain K, and (w, wK, K), w = 1 - M.
     */
    private const val DEMOD_H = """
uniform sampler2D uKM;
uniform vec2 uF1;
uniform vec2 uF2;
uniform int uR;
uniform vec4 uW[25];
uniform int uStep;
uniform int uOff;
layout(location = 0) out vec4 oA;
layout(location = 1) out vec4 oB;
layout(location = 2) out vec4 oC;
vec4 carriers(vec2 p) {
  vec2 ph = 2.0 * PI * fract(vec2(dot(uF1, p), dot(uF2, p)));
  return vec4(cos(ph.x), sin(ph.x), cos(ph.y), sin(ph.y));
}
void main() {
  ivec2 q = ivec2(gl_FragCoord.xy);
  int cx = q.x * uStep + uOff;
  vec4 A = vec4(0.0), B = vec4(0.0);
  vec3 C = vec3(0.0);
  // Inside the tile the carriers turn by a fixed step from tap to tap; at its edges taps are clamped, and so are their phases.
  bool inside = cx - uR >= 0 && cx + uR < uSize.x;
  vec4 cs = carriers(vec2(float(cx - uR), float(q.y)));
  vec2 r1 = vec2(cos(2.0 * PI * uF1.x), sin(2.0 * PI * uF1.x));
  vec2 r2 = vec2(cos(2.0 * PI * uF2.x), sin(2.0 * PI * uF2.x));
  for (int i = -uR; i <= uR; i++) {
    ivec2 p = cl(ivec2(cx + i, q.y));
    float w = WT(uW, abs(i));
    vec2 km = texelFetch(uKM, p, 0).rg;
    float k = km.g;
    float m = 1.0 - km.r;
    vec4 c = inside ? cs : carriers(vec2(p));
    A += (w * m * k) * c;
    B += (w * k) * c;
    C += w * vec3(m, m * k, k);
    cs = vec4(cs.x * r1.x - cs.y * r1.y, cs.x * r1.y + cs.y * r1.x, cs.z * r2.x - cs.w * r2.y, cs.z * r2.y + cs.w * r2.x);
  }
  oA = A;
  oB = B;
  oC = vec4(C, 0.0);
}
"""

    /**
     * The vertical Gaussian of [DEMOD_H]'s channels, every [uStep]-th row: taps in pairs, each
     * pair one bilinear read between two rows ([DescreenPlan.pairs]).
     */
    private const val DEMOD_V = """
uniform sampler2D uA;
uniform sampler2D uB;
uniform sampler2D uC;
uniform vec4 uPairs[26];
uniform int uPairCount;
uniform int uStep;
uniform int uOff;
uniform int uRows;
layout(location = 0) out vec4 oA;
layout(location = 1) out vec4 oB;
layout(location = 2) out vec4 oC;
void main() {
  ivec2 q = ivec2(gl_FragCoord.xy);
  float x = (float(q.x) + 0.5) / float(textureSize(uA, 0).x);
  float y = float(q.y * uStep + uOff) + 0.5;
  vec4 A = vec4(0.0), B = vec4(0.0), C = vec4(0.0);
  for (int j = 0; j < uPairCount; j++) {
    vec2 ow = PAIR(uPairs, j);
    vec2 uv = vec2(x, (y + ow.x) / float(uRows));
    A += ow.y * texture(uA, uv);
    B += ow.y * texture(uB, uv);
    C += ow.y * texture(uC, uv);
  }
  oA = A;
  oB = B;
  oC = C;
}
"""

    /** What the demodulated channels say at a pixel, read bilinearly from the reduced grid. */
    private const val LATTICE = """
uniform sampler2D uDA;
uniform sampler2D uDB;
uniform sampler2D uDC;
uniform vec2 uF1;
uniform vec2 uF2;
uniform float uP;
uniform vec2 uAxis;
uniform float uDStep;
uniform vec2 uDOff;
uniform vec2 uDSize;
struct Lat { vec2 u; vec2 up; float tone; float conf; float confp; float bk; float bw; };
float wrapc(float d) { return d - floor(d + 0.5); }
Lat lattice(ivec2 p) {
  vec2 uv = ((vec2(p) - uDOff) / uDStep + 0.5) / uDSize;
  vec4 a = texture(uDA, uv);
  vec4 b = texture(uDB, uv);
  vec4 c = texture(uDC, uv);
  vec2 ph = fract(vec2(dot(uF1, vec2(p)), dot(uF2, vec2(p))));
  Lat l;
  l.u = vec2(wrapc(ph.x - atan(a.y, a.x) / (2.0 * PI)), wrapc(ph.y - atan(a.w, a.z) / (2.0 * PI)));
  l.up = vec2(wrapc(ph.x - atan(b.y, b.x) / (2.0 * PI)), wrapc(ph.y - atan(b.w, b.z) / (2.0 * PI)));
  l.conf = min(length(a.xy), length(a.zw)) / max(c.y, 1e-4);
  l.confp = min(length(b.xy), length(b.zw)) / max(c.z, 1e-4);
  l.tone = c.y / max(c.x, 1e-3);
  l.bk = c.z;
  l.bw = c.x;
  return l;
}
vec2 toPx(vec2 u) { return uP * vec2(u.x * uAxis.x - u.y * uAxis.y, u.x * uAxis.y + u.y * uAxis.x); }
"""

    /**
     * The lattice rules: M2, M without the screen's own dots (dot rule with its exit bridge in
     * light tones, the hole rays in a mesh); and per pixel the offset to its nearest plain-K dot
     * center, the line-free tone and flags of the lattice's clarity.
     */
    private const val RULES = """
uniform sampler2D uM;
layout(location = 0) out vec4 oM2;
layout(location = 1) out vec4 oLat;
float mAt(vec2 pos) { return texture(uM, (pos + 0.5) / vec2(uSize)).r; }
float hd(vec2 u) { return uP * length(u - floor(u) - 0.5); }
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec2 x = vec2(p);
  Lat l = lattice(p);
  vec2 o = -toPx(l.up);
  uint f = 0u;
  if (l.conf >= 0.3) f |= 1u;
  if (l.conf >= 0.15) f |= 2u;
  if (l.confp >= 0.12) f |= 4u;
  oLat = vec4(o, l.tone, float(f));
  float m = texelFetch(uM, p, 0).r;
  float m2 = m;
  if (m > 0.0) {
    float r = uP * sqrt(clamp(l.tone, 0.0, 1.0) / PI);
    bool lat = l.conf >= 0.15 && l.bw > 0.2;
    bool ok = l.tone >= 0.02 && l.tone <= 0.55 && lat;
    bool mesh = l.bk >= 0.42 && l.bk <= 0.95 && l.confp >= 0.12;
    float dist = uP * length(l.u);
    float dm = (ok && !mesh) ? ss(r + 2.0, r + 1.0, dist) : 0.0;
    if (dm > 0.0) {
      vec2 e = toPx(l.u);
      float e2 = dot(e, e);
      float rr = r + 1.5;
      float best = 0.0;
      for (int i = 0; i < 8; i++) {
        vec2 d = DIR16[i];
        float ed = dot(e, d);
        float root = sqrt(max(ed * ed - e2 + rr * rr, 0.0));
        float fw = max(-ed + root, 0.0);
        float bk = max(ed + root, 0.0);
        float vf = max(mAt(x + (fw + 0.5) * d), mAt(x + (fw + 1.5) * d));
        float vb = max(mAt(x - (bk + 0.5) * d), mAt(x - (bk + 1.5) * d));
        best = max(best, min(vf, vb));
      }
      m2 = m * (1.0 - dm * (1.0 - best));
    }
    if (mesh) {
      float rh = uP * sqrt(clamp(1.0 - l.bk, 0.0, 1.0) / PI) - 0.75;
      float best = hd(l.up) < rh ? 1.0 : 0.0;
      int n = int(ceil(1.5 * uP));
      for (int i = 0; i < 8; i++) {
        vec2 d = DIR16[i];
        vec2 s = vec2(d.x * uAxis.x + d.y * uAxis.y, -d.x * uAxis.y + d.y * uAxis.x) / uP;
        float side[2];
        for (int g = 0; g < 2; g++) {
          float sg = g == 0 ? 1.0 : -1.0;
          float v = 0.0;
          for (int t = 1; t <= n; t++) {
            if (hd(l.up + sg * float(t) * s) < rh) {
              v = mAt(x + sg * float(t) * d);
              break;
            }
          }
          side[g] = v;
        }
        best = max(best, min(side[0], side[1]));
      }
      m2 = m2 * best;
    }
  }
  oM2 = vec4(m2, 0.0, 0.0, 0.0);
}
"""

    /**
     * Fine screens' tone (no region step): horizontal Gaussians of (L(1 - M2), 1 - M2, L, M2) and,
     * wider, of the claim (plain K's lattice clear).
     */
    private const val PLAIN_H = """
uniform sampler2D uSrc;
uniform sampler2D uM2;
uniform sampler2D uLat;
uniform int uRt;
uniform vec4 uWt[25];
uniform int uRc;
uniform vec4 uWc[25];
layout(location = 0) out vec4 o0;
layout(location = 1) out vec4 o1;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec4 t = vec4(0.0);
  float c = 0.0;
  int r = max(uRt, uRc);
  for (int i = -r; i <= r; i++) {
    ivec2 q = cl(p + ivec2(i, 0));
    int a = abs(i);
    if (a <= uRt) {
      float l = lightAt(uSrc, q);
      float m = texelFetch(uM2, q, 0).r;
      t += WT(uWt, a) * vec4(l * (1.0 - m), 1.0 - m, l, m);
    }
    if (a <= uRc) c += WT(uWc, a) * ((uint(texelFetch(uLat, q, 0).a + 0.5) & 4u) != 0u ? 1.0 : 0.0);
  }
  o0 = t;
  o1 = vec4(c, 0.0, 0.0, 0.0);
}
"""

    /** Blends this screen's output into the page so far: [uFinal] writes 8-bit RGBA, else the float accumulator (RGB, claimed). */
    private const val BLEND = """
uniform sampler2D uSrc;
uniform sampler2D uAcc;
uniform int uFirst;
uniform int uFinal;
out vec4 oOut;
void blend(ivec2 p, float kout, float claim) {
  vec4 src = texelFetch(uSrc, p, 0);
  float y = dot(src.rgb, vec3(0.299, 0.587, 0.114));
  vec3 o = clamp(src.rgb + ((1.0 - kout) - y), 0.0, 1.0);
  vec4 acc = uFirst == 1 ? vec4(src.rgb, 0.0) : texelFetch(uAcc, p, 0);
  float w = claim * (1.0 - acc.a);
  vec3 rgb = acc.rgb * (1.0 - w) + o * w;
  if (uFinal == 1) oOut = vec4(floor(rgb * 255.0 + 0.5) / 255.0, src.a);
  else oOut = vec4(rgb, acc.a + w);
}
"""

    /**
     * [PLAIN_H]'s vertical Gaussians and the compose in linear light, encoded back: tone without
     * lines, plain mean in dense mesh; claimed where plain K's lattice is clear.
     */
    private const val PLAIN_V = """
uniform sampler2D uM2;
uniform sampler2D uT0;
uniform sampler2D uT1;
uniform int uRt;
uniform vec4 uWt[25];
uniform int uRc;
uniform vec4 uWc[25];
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec4 t = vec4(0.0);
  float c = 0.0;
  int r = max(uRt, uRc);
  for (int i = -r; i <= r; i++) {
    ivec2 q = cl(p + ivec2(0, i));
    int a = abs(i);
    if (a <= uRt) t += WT(uWt, a) * texelFetch(uT0, q, 0);
    if (a <= uRc) c += WT(uWc, a) * texelFetch(uT1, q, 0).r;
  }
  float l = lightAt(uSrc, p);
  float m2 = texelFetch(uM2, p, 0).r;
  float lnorm = t.y > 1e-3 ? t.x / max(t.y, 1e-3) : t.z;
  float lmix = lnorm + (t.z - lnorm) * ss(0.4, 0.7, t.w);
  blend(p, 1.0 - toSrgb(m2 * l + (1.0 - m2) * lmix), ss(0.3, 0.7, c));
}
"""

    /**
     * Region, horizontal: Gaussians of K (0.7 px, 0.35 P, 0.5 P) and the reach of the dark seed
     * (K >= 0.25) for its closing.
     */
    private const val REGION_A = """
uniform sampler2D uSrc;
uniform int uRa;
uniform vec4 uWa[25];
uniform int uRb;
uniform vec4 uWb[25];
uniform int uRc;
uniform vec4 uWc[25];
uniform int uReach;
out vec4 oOut;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  int r = max(max(uRa, uRb), max(uRc, uReach));
  vec3 s = vec3(0.0);
  float reach = FAR;
  for (int i = -r; i <= r; i++) {
    float k = lumaK(uSrc, p + ivec2(i, 0));
    int a = abs(i);
    if (a <= uRa) s.x += WT(uWa, a) * k;
    if (a <= uRb) s.y += WT(uWb, a) * k;
    if (a <= uRc) s.z += WT(uWc, a) * k;
    if (a <= uReach && k >= 0.25) reach = min(reach, float(a));
  }
  oOut = vec4(s, reach);
}
"""

    /**
     * Region, vertical: the Gaussians done, the seed's dilation, the rim of lines (M2 within 2 px),
     * dark and clear dot pixels; K blurred 0.7 px (and without the rim) for the cell check.
     */
    private const val REGION_B = """
uniform sampler2D uSrc;
uniform sampler2D uM2;
uniform sampler2D uLat;
uniform sampler2D uA;
uniform int uRa;
uniform vec4 uWa[25];
uniform int uRb;
uniform vec4 uWb[25];
uniform int uRc;
uniform vec4 uWc[25];
uniform int uReach;
uniform float uDisc2;
layout(location = 0) out vec4 oKb;
layout(location = 1) out vec4 oFlags;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  int r = max(max(uRa, uRb), max(uRc, uReach));
  vec3 s = vec3(0.0);
  bool dil = false;
  for (int i = -r; i <= r; i++) {
    vec4 v = texelFetch(uA, cl(p + ivec2(0, i)), 0);
    int a = abs(i);
    if (a <= uRa) s.x += WT(uWa, a) * v.x;
    if (a <= uRb) s.y += WT(uWb, a) * v.y;
    if (a <= uRc) s.z += WT(uWc, a) * v.z;
    if (a <= uReach && v.w * v.w + float(i * i) <= uDisc2) dil = true;
  }
  bool rim = false;
  for (int dy = -2; dy <= 2; dy++) {
    for (int dx = -2; dx <= 2; dx++) {
      if (dx * dx + dy * dy <= 4 && texelFetch(uM2, cl(p + ivec2(dx, dy)), 0).r >= 0.5) rim = true;
    }
  }
  float k = lumaK(uSrc, p);
  float m2 = texelFetch(uM2, p, 0).r;
  uint lf = uint(texelFetch(uLat, p, 0).a + 0.5);
  bool dark = k >= 0.25 && m2 < 0.5;
  uint f = 0u;
  if (dil) f |= 1u;
  if (dark && !rim && has(lf, 1u)) f |= 2u;
  if (dark) f |= 4u;
  if (s.y >= 0.3) f |= 8u;
  if (s.z >= 0.5 && has(lf, 4u)) f |= 16u;
  oKb = vec4(s.x, rim ? 0.0 : s.x, 0.0, 0.0);
  oFlags = vec4(float(f) / 255.0, 0.0, 0.0, 0.0);
}
"""

    /** Region, horizontal: reaches of the closing's erosion (not dilated), of clear dots on a clear lattice, and of the sparse opening's erosion (not dark; off the page counts). */
    private const val REGION_C = """
uniform sampler2D uFlags;
uniform int uRc;
uniform int uRn;
uniform int uRs;
out vec4 oOut;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  int r = max(uRc, max(uRn, uRs));
  vec3 reach = vec3(FAR);
  for (int i = -r; i <= r; i++) {
    ivec2 q = p + ivec2(i, 0);
    uint f = bitsAt(uFlags, q);
    float a = float(abs(i));
    if (abs(i) <= uRc && !has(f, 1u)) reach.x = min(reach.x, a);
    if (abs(i) <= uRn && has(f, 2u)) reach.y = min(reach.y, a);
    if (abs(i) <= uRs && (!inPage(q) || !has(f, 4u))) reach.z = min(reach.z, a);
  }
  oOut = vec4(reach / 255.0, 0.0);
}
"""

    /**
     * Region, vertical: the closing done, clear dots near, the dark pixels eroded; the cell check
     * (a dot where the lattice predicts one, isolated in light tones) and the region R.
     */
    private const val REGION_D = """
uniform sampler2D uSrc;
uniform sampler2D uFlags;
uniform sampler2D uLat;
uniform sampler2D uKb;
uniform sampler2D uC;
uniform int uRc;
uniform float uDiscC;
uniform int uRn;
uniform float uDiscN;
uniform int uRs;
uniform float uDiscS;
uniform float uP;
out vec4 oOut;
float kbAt(vec2 pos, int c) { return texture(uKb, (pos + 0.5) / vec2(uSize))[c]; }
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  int r = max(uRc, max(uRn, uRs));
  bool hole = false, near = false, cut = false;
  for (int i = -r; i <= r; i++) {
    ivec2 q = p + ivec2(0, i);
    vec3 v = floor(texelFetch(uC, cl(q), 0).rgb * 255.0 + 0.5);
    float i2 = float(i * i);
    if (abs(i) <= uRc && v.x * v.x + i2 <= uDiscC) hole = true;
    if (abs(i) <= uRn && v.y * v.y + i2 <= uDiscN) near = true;
    if (abs(i) <= uRs && (!inPage(q) || v.z * v.z + i2 <= uDiscS)) cut = true;
  }
  uint f = bitsAt(uFlags, p);
  bool dark = has(f, 4u);
  vec4 lat = texelFetch(uLat, p, 0);
  vec2 c = vec2(p) + lat.xy;
  float t = clamp(lat.z, 0.0, 1.0);
  float rp = uP * sqrt(t / PI);
  float gap = uP - 2.0 * rp;
  float ring = rp + clamp(gap / 2.0, 0.0, 1.5);
  bool ink = kbAt(c, 0) >= 0.15;
  bool meshk = has(f, 8u);
  float mx = 0.0;
  for (int i = 0; i < 8; i++) mx = max(mx, kbAt(c + ring * DIR8[i], 1));
  bool light = t <= 0.45 && gap >= 1.0;
  ink = ink && (!light || mx < 0.45);
  meshk = meshk && !light;
  bool indisc = length(lat.xy) <= rp + 1.5;
  bool region = !hole && (ink || meshk || (dark && indisc));
  uint o = 0u;
  if (region) o |= 1u;
  if (near || has(f, 16u)) o |= 2u;
  if (dark && !cut) o |= 4u;
  if (indisc) o |= 8u;
  oOut = vec4(float(o) / 255.0, 0.0, 0.0, 0.0);
}
"""

    /** Region, horizontal: Gaussian of R (0.4 P), reach of the gate (off the page counts) and of the eroded dark pixels. */
    private const val REGION_E = """
uniform sampler2D uFlags;
uniform int uRr;
uniform vec4 uWr[25];
uniform int uRg;
uniform int uRs;
out vec4 oOut;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  int r = max(uRr, max(uRg, uRs));
  float s = 0.0;
  vec2 reach = vec2(FAR);
  for (int i = -r; i <= r; i++) {
    ivec2 q = p + ivec2(i, 0);
    uint f = bitsAt(uFlags, q);
    int a = abs(i);
    if (a <= uRr && has(f, 1u)) s += WT(uWr, a);
    if (a <= uRg && (!inPage(q) || has(f, 2u))) reach.x = min(reach.x, float(a));
    if (a <= uRs && inPage(q) && has(f, 4u)) reach.y = min(reach.y, float(a));
  }
  oOut = vec4(s, reach, 0.0);
}
"""

    /** Region, vertical: R rounded, the gate dilated, the big dark blobs (the opening). */
    private const val REGION_F = """
uniform sampler2D uE;
uniform int uRr;
uniform vec4 uWr[25];
uniform int uRg;
uniform float uDiscG;
uniform int uRs;
uniform float uDiscS;
out vec4 oOut;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  int r = max(uRr, max(uRg, uRs));
  float s = 0.0;
  bool gate = false, big = false;
  for (int i = -r; i <= r; i++) {
    ivec2 q = p + ivec2(0, i);
    vec4 v = texelFetch(uE, cl(q), 0);
    float i2 = float(i * i);
    int a = abs(i);
    if (a <= uRr) s += WT(uWr, a) * v.x;
    if (a <= uRg && (!inPage(q) || v.y * v.y + i2 <= uDiscG)) gate = true;
    if (a <= uRs && inPage(q) && v.z * v.z + i2 <= uDiscS) big = true;
  }
  uint o = 0u;
  if (s >= 0.35) o |= 1u;
  if (gate) o |= 2u;
  if (big) o |= 4u;
  oOut = vec4(float(o) / 255.0, 0.0, 0.0, 0.0);
}
"""

    /** Region, horizontal: reach of the gate's holes (erosion; off the page counts as gate). */
    private const val REGION_G = """
uniform sampler2D uFlags;
uniform int uRg;
out vec4 oOut;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  float reach = FAR;
  for (int i = -uRg; i <= uRg; i++) {
    ivec2 q = p + ivec2(i, 0);
    if (inPage(q) && !has(bitsAt(uFlags, q), 2u)) reach = min(reach, float(abs(i)));
  }
  oOut = vec4(reach / 255.0, 0.0, 0.0, 0.0);
}
"""

    /** Region, vertical: the gate closed; R inside it. */
    private const val REGION_H = """
uniform sampler2D uG;
uniform sampler2D uFlags;
uniform int uRg;
uniform float uDiscG;
out vec4 oOut;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  bool hole = false;
  for (int i = -uRg; i <= uRg; i++) {
    ivec2 q = p + ivec2(0, i);
    if (inPage(q) && reachAt(uG, q, 0) * reachAt(uG, q, 0) + float(i * i) <= uDiscG) hole = true;
  }
  bool r = has(bitsAt(uFlags, p), 1u) && !hole;
  oOut = vec4(r ? 1.0 : 0.0, 0.0, 0.0, 0.0);
}
"""

    /** Region, horizontal: reach of R for the edge dots. */
    private const val REGION_I = """
uniform sampler2D uR;
uniform int uRe;
out vec4 oOut;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  float reach = FAR;
  for (int i = -uRe; i <= uRe; i++) {
    if (texelFetch(uR, cl(p + ivec2(i, 0)), 0).r > 0.5) reach = min(reach, float(abs(i)));
  }
  oOut = vec4(reach / 255.0, 0.0, 0.0, 0.0);
}
"""

    /** Region, vertical: dark dot pixels in their disc next to R join it. */
    private const val REGION_J = """
uniform sampler2D uI;
uniform sampler2D uR;
uniform sampler2D uFlags;
uniform sampler2D uFlags2;
uniform int uRe;
uniform float uDiscE;
out vec4 oOut;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  bool near = false;
  for (int i = -uRe; i <= uRe; i++) {
    float v = reachAt(uI, p + ivec2(0, i), 0);
    if (v * v + float(i * i) <= uDiscE) near = true;
  }
  bool r = texelFetch(uR, p, 0).r > 0.5 || (near && has(bitsAt(uFlags, p), 4u) && has(bitsAt(uFlags2, p), 8u));
  oOut = vec4(r ? 1.0 : 0.0, 0.0, 0.0, 0.0);
}
"""

    /** Region, horizontal: the antialiasing Gaussian (0.7 px) of R. */
    private const val REGION_K = """
uniform sampler2D uR;
uniform int uRa;
uniform vec4 uWa[25];
out vec4 oOut;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  float s = 0.0;
  for (int i = -uRa; i <= uRa; i++) s += WT(uWa, abs(i)) * texelFetch(uR, cl(p + ivec2(i, 0)), 0).r;
  oOut = vec4(s, 0.0, 0.0, 0.0);
}
"""

    /** Region, vertical: R antialiased; with L, M2 and the sparse dot remnants for the tone. */
    private const val REGION_L = """
uniform sampler2D uSrc;
uniform sampler2D uM2;
uniform sampler2D uK;
uniform sampler2D uFlags;
uniform sampler2D uFlags2;
uniform sampler2D uFlags3;
uniform int uRa;
uniform vec4 uWa[25];
out vec4 oOut;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  float ra = 0.0;
  for (int i = -uRa; i <= uRa; i++) ra += WT(uWa, abs(i)) * texelFetch(uK, cl(p + ivec2(0, i)), 0).r;
  bool small = has(bitsAt(uFlags, p), 4u) && ra < 0.5 && !has(bitsAt(uFlags3, p), 4u) && has(bitsAt(uFlags2, p), 8u);
  oOut = vec4(ra, lightAt(uSrc, p), texelFetch(uM2, p, 0).r, small ? 1.0 : 0.0);
}
"""

    /**
     * Tone, horizontal, of L: over R (rb) without lines, over R, beside R without lines (sparse),
     * outside R (1.5 px), and the sparse remnants' density.
     */
    private const val TONE_H = """
uniform sampler2D uT;
uniform int uRt;
uniform vec4 uWt[25];
uniform int uRo;
uniform vec4 uWo[25];
uniform int uRs;
uniform vec4 uWs[25];
layout(location = 0) out vec4 o0;
layout(location = 1) out vec4 o1;
layout(location = 2) out vec4 o2;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  vec4 a = vec4(0.0), b = vec4(0.0);
  float c = 0.0;
  int r = max(uRt, max(uRo, uRs));
  for (int i = -r; i <= r; i++) {
    vec4 v = texelFetch(uT, cl(p + ivec2(i, 0)), 0);
    float rb = v.x >= 0.5 ? 1.0 : 0.0;
    float l = v.y;
    float w = 1.0 - v.z;
    int n = abs(i);
    if (n <= uRt) {
      float g = WT(uWt, n);
      a += g * vec4(l * w * rb, w * rb, l * rb, rb);
      b.xy += g * vec2(l * w * (1.0 - rb), w * (1.0 - rb));
    }
    if (n <= uRo) b.zw += WT(uWo, n) * vec2(l * (1.0 - rb), 1.0 - rb);
    if (n <= uRs) c += WT(uWs, n) * v.w;
  }
  o0 = a;
  o1 = b;
  o2 = vec4(c, 0.0, 0.0, 0.0);
}
"""


    /**
     * Tone, vertical (taps in bilinear pairs, as [DEMOD_V]), and the compose in linear light:
     * out L = M2 L + (1 - M2) (R tone + (1 - R) L), sparse remnants smoothed; encoded back.
     */
    private const val TONE_V = """
uniform sampler2D uT;
uniform sampler2D uLat;
uniform sampler2D uH0;
uniform sampler2D uH1;
uniform sampler2D uH2;
uniform vec4 uPt[26];
uniform int uPtCount;
uniform vec4 uPo[26];
uniform int uPoCount;
uniform vec4 uPs[26];
uniform int uPsCount;
void main() {
  ivec2 p = ivec2(gl_FragCoord.xy);
  float x = (float(p.x) + 0.5) / float(uSize.x);
  float y = float(p.y) + 0.5;
  float h = float(uSize.y);
  vec4 a = vec4(0.0), b = vec4(0.0);
  float c = 0.0;
  for (int j = 0; j < uPtCount; j++) {
    vec2 ow = PAIR(uPt, j);
    vec2 uv = vec2(x, (y + ow.x) / h);
    a += ow.y * texture(uH0, uv);
    b.xy += ow.y * texture(uH1, uv).xy;
  }
  for (int j = 0; j < uPoCount; j++) {
    vec2 ow = PAIR(uPo, j);
    b.zw += ow.y * texture(uH1, vec2(x, (y + ow.x) / h)).zw;
  }
  for (int j = 0; j < uPsCount; j++) {
    vec2 ow = PAIR(uPs, j);
    c += ow.y * texture(uH2, vec2(x, (y + ow.x) / h)).r;
  }
  vec4 v = texelFetch(uT, p, 0);
  float ra = v.x;
  float l = v.y;
  float m2 = v.z;
  float rb = ra >= 0.5 ? 1.0 : 0.0;
  float plain = a.w > 1e-3 ? a.z / max(a.w, 1e-3) : l;
  float lnorm = a.y > 1e-3 ? a.x / max(a.y, 1e-3) : plain;
  float mfrac = a.w > 1e-3 ? (a.w - a.y) / max(a.w, 1e-3) : 0.0;
  float lmix = lnorm + (plain - lnorm) * ss(0.4, 0.7, mfrac);
  float ko = b.w > 1e-3 ? b.z / max(b.w, 1e-3) : lmix;
  float bg = rb > 0.5 ? ko : l;
  float tone = ra * lmix + (1.0 - ra) * bg;
  float ls = b.y > 1e-3 ? b.x / max(b.y, 1e-3) : l;
  bool lat = (uint(texelFetch(uLat, p, 0).a + 0.5) & 2u) != 0u;
  float sp = lat ? ss(0.0, 0.01, c) * (1.0 - ra) : 0.0;
  tone = tone * (1.0 - sp) + ls * sp;
  blend(p, 1.0 - toSrgb(m2 * l + (1.0 - m2) * tone), ra);
}
"""

    private val bodies = mapOf(
        "luma" to LUMA,
        "erode" to ERODE,
        "dilate" to DILATE,
        "demod_h" to DEMOD_H,
        "demod_v" to DEMOD_V,
        "rules" to LATTICE + RULES,
        "plain_h" to PLAIN_H,
        "plain_v" to BLEND + PLAIN_V,
        "region_a" to REGION_A,
        "region_b" to REGION_B,
        "region_c" to REGION_C,
        "region_d" to REGION_D,
        "region_e" to REGION_E,
        "region_f" to REGION_F,
        "region_g" to REGION_G,
        "region_h" to REGION_H,
        "region_i" to REGION_I,
        "region_j" to REGION_J,
        "region_k" to REGION_K,
        "region_l" to REGION_L,
        "tone_h" to TONE_H,
        "tone_v" to BLEND + TONE_V
    )

    /** The programs' names. */
    val names: Set<String> get() = bodies.keys

    /** The fragment source of program [name]. */
    fun source(name: String): String = COMMON + (bodies[name] ?: throw IllegalArgumentException("no program $name"))
}
