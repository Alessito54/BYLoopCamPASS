/*
 * vcam_yuv_shim: lets AOSP's virtual_camera run on a GLES driver without
 * GL_EXT_YUV_target (ANGLE on SwiftShader, as used by cuttlefish-mac).
 *
 * The stock service renders into YUV hardware buffers through external
 * textures. This library is loaded ahead of libEGL/libGLESv2 and, only for
 * calls made by the virtual_camera executable itself:
 *   - renders into an internal RGBA8 texture instead of the YUV buffer;
 *   - on glFinish() converts the result to BT.601 full range YUV 4:2:0 and
 *     writes it into the real hardware buffer with the CPU.
 * Calls coming from other libraries (libgui...) are forwarded untouched.
 */
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define TAG "VcamYuvShim"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define EXPORT __attribute__((visibility("default")))
#define FROM_SERVICE() from_service(__builtin_return_address(0))
#define REAL(ret, name, args) \
  static ret(*real) args;     \
  if (!real) real = (ret(*) args)must_find(#name)

#define MAX_TARGETS 64

typedef struct Target {
  pid_t owner; /* Render thread: GL names below belong to its context. */
  AHardwareBuffer* buffer; /* Owned by the service, outlives this struct. */
  int width, height;
  GLuint external_texture; /* Name the service knows. */
  GLuint rgba_texture;     /* Where rendering really happens. */
  GLuint framebuffer;
  uint8_t* rgba;
} Target;

/*
 * One GL context per render thread, so names are only compared within a thread. The table is
 * shared because the service may destroy targets from a binder thread once rendering has ended.
 */
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static Target* g_targets[MAX_TARGETS];
static _Thread_local AHardwareBuffer* t_pending_buffer;
static _Thread_local GLuint t_external_texture;
static _Thread_local GLuint t_framebuffer;

static void* must_find(const char* name) {
  void* symbol = dlsym(RTLD_NEXT, name);
  if (!symbol) {
    LOGE("Missing symbol %s", name);
    abort();
  }
  return symbol;
}

static int from_service(const void* address) {
  static uintptr_t base;
  Dl_info info;
  if (!dladdr(address, &info) || !info.dli_fname) return 0;
  if (base) return (uintptr_t)info.dli_fbase == base;
  const char* slash = strrchr(info.dli_fname, '/');
  if (strcmp(slash ? slash + 1 : info.dli_fname, "virtual_camera") != 0) return 0;
  base = (uintptr_t)info.dli_fbase;
  return 1;
}

static Target* find(const void* image, GLuint texture, GLuint framebuffer) {
  Target* found = NULL;
  const pid_t self = gettid();
  pthread_mutex_lock(&g_lock);
  for (int i = 0; i < MAX_TARGETS && !found; i++) {
    Target* t = g_targets[i];
    if (!t || t->owner != self) continue;
    if ((image && t == image) || (texture && t->external_texture == texture) ||
        (framebuffer && t->framebuffer == framebuffer))
      found = t;
  }
  pthread_mutex_unlock(&g_lock);
  return found;
}

/* ---- Capability checks ------------------------------------------------- */

EXPORT const GLubyte* glGetString(GLenum name) {
  REAL(const GLubyte*, glGetString, (GLenum));
  const GLubyte* value = real(name);
  if (name != GL_EXTENSIONS || !value || !FROM_SERVICE() ||
      strstr((const char*)value, "GL_EXT_YUV_target"))
    return value;
  static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
  static char* extended;
  pthread_mutex_lock(&lock);
  if (!extended) {
    static const char extra[] = " GL_EXT_YUV_target";
    size_t length = strlen((const char*)value);
    extended = malloc(length + sizeof(extra));
    if (extended) {
      memcpy(extended, value, length);
      memcpy(extended + length, extra, sizeof(extra));
      LOGI("Emulating GL_EXT_YUV_target with CPU conversion");
    }
  }
  const GLubyte* result = extended ? (const GLubyte*)extended : value;
  pthread_mutex_unlock(&lock);
  return result;
}

static uint64_t cpu_usage(uint32_t format, uint64_t usage) {
  if (format != AHARDWAREBUFFER_FORMAT_Y8Cb8Cr8_420) return usage;
  return (usage & ~(uint64_t)AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER) |
         AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
}

EXPORT int AHardwareBuffer_isSupported(const AHardwareBuffer_Desc* desc) {
  REAL(int, AHardwareBuffer_isSupported, (const AHardwareBuffer_Desc*));
  if (!desc || !FROM_SERVICE()) return real(desc);
  AHardwareBuffer_Desc copy = *desc;
  copy.usage = cpu_usage(copy.format, copy.usage);
  return real(&copy);
}

EXPORT int AHardwareBuffer_allocate(const AHardwareBuffer_Desc* desc, AHardwareBuffer** out) {
  REAL(int, AHardwareBuffer_allocate, (const AHardwareBuffer_Desc*, AHardwareBuffer**));
  if (!desc || !FROM_SERVICE()) return real(desc, out);
  AHardwareBuffer_Desc copy = *desc;
  copy.usage = cpu_usage(copy.format, copy.usage);
  return real(&copy, out);
}

/*
 * HalStream.producerUsage asks the framework for YUV buffers with GPU_RENDER_TARGET, which
 * minigbm cannot allocate here. The CPU writes them, so drop that bit while the reply is being
 * serialized. The service also sends timestamps as int64: those are nanoseconds since boot and
 * never fit in 32 bits, which tells them apart from the usage mask.
 */
#define USAGE_GPU_RENDER_TARGET 0x200LL
#define USAGE_HAL_OUTPUT 0x20230LL /* CAMERA_OUTPUT | GPU_RENDER_TARGET | CPU_WRITE_OFTEN */

EXPORT int32_t AParcel_writeInt64(void* parcel, int64_t value) {
  REAL(int32_t, AParcel_writeInt64, (void*, int64_t));
  if ((value >> 32) == 0 && (value & USAGE_HAL_OUTPUT) == USAGE_HAL_OUTPUT && FROM_SERVICE())
    value &= ~USAGE_GPU_RENDER_TARGET;
  return real(parcel, value);
}

/* ---- Shaders ------------------------------------------------------------ */

static const char kRgbaFragmentShader[] =
    "#version 300 es\n"
    "#extension GL_OES_EGL_image_external_essl3 : require\n"
    "precision mediump float;\n"
    "in vec2 vTextureCoord;\n"
    "out vec4 fragColor;\n"
    "uniform samplerExternalOES uTexture;\n"
    "void main() { fragColor = vec4(texture(uTexture, vTextureCoord).rgb, 1.0); }\n";

EXPORT void glShaderSource(GLuint shader, GLsizei count, const GLchar* const* string,
                           const GLint* length) {
  REAL(void, glShaderSource, (GLuint, GLsizei, const GLchar* const*, const GLint*));
  if (count == 1 && string && string[0] && FROM_SERVICE() &&
      strstr(string[0], "GL_EXT_YUV_target")) {
    const GLchar* replacement = kRgbaFragmentShader;
    real(shader, 1, &replacement, NULL);
    return;
  }
  real(shader, count, string, length);
}

/* ---- Render target redirection ------------------------------------------ */

EXPORT EGLClientBuffer eglGetNativeClientBufferANDROID(const AHardwareBuffer* buffer) {
  REAL(EGLClientBuffer, eglGetNativeClientBufferANDROID, (const AHardwareBuffer*));
  if (FROM_SERVICE()) t_pending_buffer = (AHardwareBuffer*)buffer;
  return real(buffer);
}

EXPORT EGLImageKHR eglCreateImageKHR(EGLDisplay display, EGLContext context, EGLenum target,
                                     EGLClientBuffer client_buffer, const EGLint* attributes) {
  REAL(EGLImageKHR, eglCreateImageKHR,
       (EGLDisplay, EGLContext, EGLenum, EGLClientBuffer, const EGLint*));
  if (!FROM_SERVICE() || target != EGL_NATIVE_BUFFER_ANDROID || !t_pending_buffer)
    return real(display, context, target, client_buffer, attributes);
  AHardwareBuffer_Desc desc;
  AHardwareBuffer_describe(t_pending_buffer, &desc);
  Target* t = calloc(1, sizeof(*t));
  if (t) t->rgba = malloc((size_t)desc.width * desc.height * 4);
  if (!t || !t->rgba) {
    free(t);
    return EGL_NO_IMAGE_KHR;
  }
  t->owner = gettid();
  t->buffer = t_pending_buffer;
  t->width = (int)desc.width;
  t->height = (int)desc.height;
  t_pending_buffer = NULL;
  pthread_mutex_lock(&g_lock);
  int slot = 0;
  while (slot < MAX_TARGETS && g_targets[slot]) slot++;
  if (slot < MAX_TARGETS) g_targets[slot] = t;
  pthread_mutex_unlock(&g_lock);
  if (slot == MAX_TARGETS) {
    LOGE("Too many render targets");
    free(t->rgba);
    free(t);
    return EGL_NO_IMAGE_KHR;
  }
  return (EGLImageKHR)t;
}

EXPORT EGLBoolean eglDestroyImageKHR(EGLDisplay display, EGLImageKHR image) {
  REAL(EGLBoolean, eglDestroyImageKHR, (EGLDisplay, EGLImageKHR));
  if (!FROM_SERVICE()) return real(display, image);
  Target* t = NULL;
  pthread_mutex_lock(&g_lock);
  for (int i = 0; i < MAX_TARGETS && !t; i++) {
    if (!g_targets[i] || (EGLImageKHR)g_targets[i] != image) continue;
    t = g_targets[i];
    g_targets[i] = NULL;
  }
  pthread_mutex_unlock(&g_lock);
  if (!t) return real(display, image);
  /* On any other thread the context, and the texture with it, is already gone. */
  if (t->rgba_texture && t->owner == gettid()) glDeleteTextures(1, &t->rgba_texture);
  free(t->rgba);
  free(t);
  return EGL_TRUE;
}

EXPORT void glBindTexture(GLenum target, GLuint texture) {
  REAL(void, glBindTexture, (GLenum, GLuint));
  if (target == GL_TEXTURE_EXTERNAL_OES && FROM_SERVICE()) t_external_texture = texture;
  real(target, texture);
}

EXPORT void glEGLImageTargetTexture2DOES(GLenum target, GLeglImageOES image) {
  REAL(void, glEGLImageTargetTexture2DOES, (GLenum, GLeglImageOES));
  Target* t = FROM_SERVICE() ? find(image, 0, 0) : NULL;
  if (t) {
    GLint previous = 0;
    t->external_texture = t_external_texture;
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &previous);
    glGenTextures(1, &t->rgba_texture);
    glBindTexture(GL_TEXTURE_2D, t->rgba_texture);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, t->width, t->height);
    glBindTexture(GL_TEXTURE_2D, (GLuint)previous);
    return;
  }
  real(target, image);
}

EXPORT void glBindFramebuffer(GLenum target, GLuint framebuffer) {
  REAL(void, glBindFramebuffer, (GLenum, GLuint));
  if (FROM_SERVICE()) t_framebuffer = framebuffer;
  real(target, framebuffer);
}

EXPORT void glFramebufferTexture2D(GLenum target, GLenum attachment, GLenum texture_target,
                                   GLuint texture, GLint level) {
  REAL(void, glFramebufferTexture2D, (GLenum, GLenum, GLenum, GLuint, GLint));
  if (texture_target == GL_TEXTURE_EXTERNAL_OES && FROM_SERVICE()) {
    Target* t = find(NULL, texture, 0);
    if (t) {
      t->framebuffer = t_framebuffer;
      real(target, attachment, GL_TEXTURE_2D, t->rgba_texture, level);
      return;
    }
  }
  real(target, attachment, texture_target, texture, level);
}

/* ---- RGBA -> YUV 4:2:0, BT.601 full range (same matrix as the service) --- */

static inline uint8_t clamp8(int v) { return (uint8_t)(v < 0 ? 0 : v > 255 ? 255 : v); }

static void luma_row(const uint8_t* restrict rgba, uint8_t* restrict y, int width) {
  for (int x = 0; x < width; x++)
    y[x] = (uint8_t)((77 * rgba[4 * x] + 150 * rgba[4 * x + 1] + 29 * rgba[4 * x + 2] + 128) >> 8);
}

static void convert(const Target* t, const AHardwareBuffer_Planes* planes) {
  const int w = t->width, h = t->height;
  const AHardwareBuffer_Plane *py = &planes->planes[0], *pu = &planes->planes[1],
                              *pv = &planes->planes[2];
  for (int row = 0; row < h; row++)
    luma_row(t->rgba + (size_t)row * w * 4, (uint8_t*)py->data + (size_t)row * py->rowStride, w);
  for (int row = 0; row < h / 2; row++) {
    const uint8_t* a = t->rgba + (size_t)(2 * row) * w * 4;
    const uint8_t* b = a + (size_t)w * 4;
    uint8_t* u = (uint8_t*)pu->data + (size_t)row * pu->rowStride;
    uint8_t* v = (uint8_t*)pv->data + (size_t)row * pv->rowStride;
    const uint32_t us = pu->pixelStride, vs = pv->pixelStride;
    for (int x = 0; x < w / 2; x++) {
      const uint8_t *p = a + 8 * x, *q = b + 8 * x;
      const int red = p[0] + p[4] + q[0] + q[4];
      const int green = p[1] + p[5] + q[1] + q[5];
      const int blue = p[2] + p[6] + q[2] + q[6];
      u[x * us] = clamp8(((-43 * red - 85 * green + 128 * blue + 512) >> 10) + 128);
      v[x * vs] = clamp8(((128 * red - 107 * green - 21 * blue + 512) >> 10) + 128);
    }
  }
}

static int64_t now_us(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return ts.tv_sec * 1000000LL + ts.tv_nsec / 1000;
}

EXPORT void glFinish(void) {
  REAL(void, glFinish, (void));
  Target* t = FROM_SERVICE() ? find(NULL, 0, t_framebuffer) : NULL;
  if (!t) {
    real();
    return;
  }
  const int64_t start = now_us();
  glPixelStorei(GL_PACK_ALIGNMENT, 4);
  glReadPixels(0, 0, t->width, t->height, GL_RGBA, GL_UNSIGNED_BYTE, t->rgba);
  const int64_t read_done = now_us();
  AHardwareBuffer_Planes planes;
  int status = AHardwareBuffer_lockPlanes(t->buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1,
                                          NULL, &planes);
  if (status != 0) {
    LOGE("lockPlanes failed: %d", status);
    return;
  }
  if (planes.planeCount == 3)
    convert(t, &planes);
  else
    LOGE("Unexpected plane count %u", planes.planeCount);
  AHardwareBuffer_unlock(t->buffer, NULL);
  static _Thread_local int frames;
  static _Thread_local int64_t read_us, convert_us;
  read_us += read_done - start;
  convert_us += now_us() - read_done;
  if (++frames == 300) {
    LOGI("%dx%d average: render+read %.2f ms, convert %.2f ms", t->width, t->height,
         read_us / 300000.0, convert_us / 300000.0);
    frames = 0;
    read_us = convert_us = 0;
  }
}
