#include <android/log.h>
#include <android/native_window.h>
#include <EGL/egl.h>
#include <GLES3/gl31.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <cstdarg>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <vector>
#include <unistd.h>

namespace {
using Proc = void (*)();
using Next = Proc (*)(void *, const char *);
char reportPath[256]{};
void report(const char *format, ...) {
    char line[1024];
    va_list args;
    va_start(args, format);
    vsnprintf(line, sizeof(line), format, args);
    va_end(args);
    __android_log_write(ANDROID_LOG_INFO, "GenshinResolution", line);
    if (FILE *file = reportPath[0] ? fopen(reportPath, "a") : nullptr) {
        fprintf(file, "%s\n", line);
        fclose(file);
    }
}
#define GL_FUNCTIONS(F)                                                                                    \
    F(glUniform2ui)                                                                                        \
    F(glUniform4fv) F(glUniform4f) F(glUseProgram) F(glBindBuffer) F(glGetIntegerv) F(glGetString) F(      \
        glGetBooleanv) F(glIsEnabled) F(glBindTexture) F(glActiveTexture) F(glTexStorage2D)                \
        F(glTexImage2D) F(glTexSubImage2D) F(glCopyTexSubImage2D) F(glCopyTexImage2D) F(glGenerateMipmap)  \
            F(glBindImageTexture) F(glGetTexParameteriv) F(glGetTexLevelParameteriv) F(glDeleteTextures)   \
                F(glBindFramebuffer) F(glFramebufferTexture2D) F(glFramebufferTextureLayer)                \
                    F(glFramebufferRenderbuffer) F(glDeleteFramebuffers) F(glBindRenderbuffer)             \
                        F(glRenderbufferStorage) F(glDeleteRenderbuffers) F(glGetRenderbufferParameteriv)  \
                            F(glGetFramebufferAttachmentParameteriv) F(glCheckFramebufferStatus)           \
                                F(glViewport) F(glScissor) F(glBlitFramebuffer) F(glClear)                 \
                                    F(glClearBufferfv) F(glGetUniformLocation) F(glGetProgramiv)           \
                                        F(glGetActiveUniform) F(glGetUniformiv) F(glLinkProgram)           \
                                            F(glDeleteProgram) F(glDrawElements) F(glDrawArrays)           \
                                                F(glDrawRangeElements) F(glDrawArraysInstanced)            \
                                                    F(glDrawElementsInstanced) F(eglCreateContext)         \
                                                        F(eglDestroyContext) F(eglCreateWindowSurface)     \
                                                            F(eglDestroySurface) F(eglMakeCurrent)         \
                                                                F(eglGetCurrentContext)                    \
                                                                    F(eglGetCurrentDisplay)                \
                                                                        F(eglGetCurrentSurface)            \
                                                                            F(eglQuerySurface)             \
                                                                                F(eglSwapBuffers)
#define DECLARE(name) decltype(&name) next_##name;
GL_FUNCTIONS(DECLARE)
#undef DECLARE

struct Size {
    int w{}, h{};
    bool operator==(Size other) const { return w == other.w && h == other.h; }
    bool operator<(Size other) const { return std::tie(w, h) < std::tie(other.w, other.h); }
};
Size source, target, originalWindow, requestedWindow;
std::map<Size, Size> stageSizes;
struct Window {
    ANativeWindow *native{};
    bool applied{};
    explicit Window(ANativeWindow *w) : native(w) { ANativeWindow_acquire(native); }
    ~Window() { ANativeWindow_release(native); }
};
std::mutex windowLock;
std::map<EGLSurface, std::shared_ptr<Window>> windows;
struct Image {
    Size logical, physical;
    GLenum format{}, layout{}, type{};
    bool immutable{}, pending{};
};
struct Objects {
    std::mutex lock;
    std::map<GLuint, Image> textures, buffers;
};
struct Attachment {
    GLuint name{};
    bool texture{};
    Image image{};
    bool supported{true};
};
struct Framebuffer {
    std::map<GLenum, Attachment> attachments;
};
using Box = std::array<GLint, 4>;
struct PixelUniforms {
    enum Kind { Screen, Texel, Dof, InvSize };
    struct TexelValue {
        std::array<GLfloat, 4> original;
        Size applied;
    };
    std::map<GLint, Kind> vectors;
    std::map<GLint, GLint> texelSamplers;
    std::map<GLint, TexelValue> texelValues;
    GLint easu{-1}, easuCount{}, outputSize{-1};
    bool rcas{};
};

struct Context {
    std::shared_ptr<Window> window;
    EGLDisplay display{};
    EGLSurface eglSurface{};
    std::set<Size> stageReports, surfaceReports;
    std::set<std::pair<GLuint, Size>> inspectedStages;
    bool upscaleReported{};
    GLuint program{};
    std::map<GLuint, PixelUniforms> pixelPrograms;
    std::shared_ptr<Objects> objects = std::make_shared<Objects>();
    bool initialized{}, enabled{}, measured{}, presented{}, traceWindow{}, samplingReported{};
    int limit{};
    GLuint draw{}, read{};
    Box viewport{}, scissor{};
    Size surface, logical, physical;
    std::map<GLuint, Framebuffer> fbos;
    std::map<GLuint, std::string> paths;
    std::map<GLuint, std::vector<GLint>> samplers;
    std::set<Size> candidates;
    std::string windowPath;
};
std::mutex contextsLock;
std::map<EGLContext, std::shared_ptr<Context>> contexts;
thread_local std::shared_ptr<Context> current;
GLint integer(GLenum key) {
    GLint value{};
    next_glGetIntegerv(key, &value);
    return value;
}
void selectContext(EGLContext id) {
    std::lock_guard<std::mutex> guard(contextsLock);
    if (!id) {
        current.reset();
        return;
    }
    auto &context = contexts[id];
    if (!context)
        context = std::make_shared<Context>();
    current = context;
}
Context *state() {
    if (!current && next_eglGetCurrentContext)
        selectContext(next_eglGetCurrentContext());
    if (!current)
        return nullptr;
    Context &c = *current;
    if (!c.initialized) {
        c.initialized = true;
        int major{}, minor{};
        const auto *version = reinterpret_cast<const char *>(next_glGetString(GL_VERSION));
        if (version)
            sscanf(version, "OpenGL ES %d.%d", &major, &minor);
        c.enabled = major > 3 || (major == 3 && minor >= 1);
        if (c.enabled) {
            GLint dims[2];
            next_glGetIntegerv(GL_MAX_VIEWPORT_DIMS, dims);
            c.limit = std::min(
                {integer(GL_MAX_TEXTURE_SIZE), integer(GL_MAX_RENDERBUFFER_SIZE), dims[0], dims[1]});
            next_glGetIntegerv(GL_VIEWPORT, c.viewport.data());
            next_glGetIntegerv(GL_SCISSOR_BOX, c.scissor.data());
            c.draw = integer(GL_DRAW_FRAMEBUFFER_BINDING);
            c.read = integer(GL_READ_FRAMEBUFFER_BINDING);
            report("GPU limit %d", c.limit);
        }
    }
    return c.enabled ? &c : nullptr;
}
Size intended(const Context &c, Size size) {
    if (!source.w || !target.w || std::max(target.w, target.h) > c.limit)
        return size;
    if (!size.w || !size.h)
        return size;
    if (!stageSizes.empty()) {
        auto it = stageSizes.find(size);
        if (it != stageSizes.end() && std::max(it->second.w, it->second.h) <= c.limit)
            return it->second;
        return size;
    }
    if (size == source)
        return target;
    for (int divisor : {2, 4}) {
        if (size.w * divisor == source.w && size.h * divisor == source.h)
            return {std::max(1, int(std::lround(double(target.w) / divisor))),
                    std::max(1, int(std::lround(double(target.h) / divisor)))};
    }
    // Full-frame postprocessing can have its own intermediate upscale before presentation.
    if (size.w >= source.w && size.h >= source.h && size.w < target.w && size.h < target.h &&
        std::abs(double(size.w) * source.h / size.h - source.w) <= 4.0)
        return target;
    return size;
}
bool formatInfo(GLenum f, GLenum &layout, GLenum &type) {
    switch (f) {
    case GL_R16F:
        layout = GL_RED;
        type = GL_HALF_FLOAT;
        break;
    case GL_R32F:
        layout = GL_RED;
        type = GL_FLOAT;
        break;
    case GL_R8:
        layout = GL_RED;
        type = GL_UNSIGNED_BYTE;
        break;
    case GL_RG8:
        layout = GL_RG;
        type = GL_UNSIGNED_BYTE;
        break;
    case GL_RGB8:
        layout = GL_RGB;
        type = GL_UNSIGNED_BYTE;
        break;
    case GL_RGBA8:
    case GL_SRGB8_ALPHA8:
        layout = GL_RGBA;
        type = GL_UNSIGNED_BYTE;
        break;
    case GL_RGB565:
        layout = GL_RGB;
        type = GL_UNSIGNED_SHORT_5_6_5;
        break;
    case GL_RGB10_A2:
        layout = GL_RGBA;
        type = GL_UNSIGNED_INT_2_10_10_10_REV;
        break;
    case GL_R11F_G11F_B10F:
        layout = GL_RGB;
        type = GL_UNSIGNED_INT_10F_11F_11F_REV;
        break;
    case GL_RGBA16F:
        layout = GL_RGBA;
        type = GL_HALF_FLOAT;
        break;
    case GL_DEPTH_COMPONENT16:
        layout = GL_DEPTH_COMPONENT;
        type = GL_UNSIGNED_SHORT;
        break;
    case GL_DEPTH_COMPONENT24:
        layout = GL_DEPTH_COMPONENT;
        type = GL_UNSIGNED_INT;
        break;
    case GL_DEPTH_COMPONENT32F:
        layout = GL_DEPTH_COMPONENT;
        type = GL_FLOAT;
        break;
    case GL_DEPTH24_STENCIL8:
        layout = GL_DEPTH_STENCIL;
        type = GL_UNSIGNED_INT_24_8;
        break;
    case GL_DEPTH32F_STENCIL8:
        layout = GL_DEPTH_STENCIL;
        type = GL_FLOAT_32_UNSIGNED_INT_24_8_REV;
        break;
    default:
        return false;
    }
    return true;
}
void finalize(Context &c, GLuint name, bool attached) {
    auto it = c.objects->textures.find(name);
    if (it == c.objects->textures.end() || !it->second.pending)
        return;
    Image &im = it->second;
    const GLuint previous = integer(GL_TEXTURE_BINDING_2D);
    if (previous != name)
        next_glBindTexture(GL_TEXTURE_2D, name);
    const Size size = attached ? intended(c, im.logical) : im.logical;
    if (im.immutable)
        next_glTexStorage2D(GL_TEXTURE_2D, 1, im.format, size.w, size.h);
    else if (!(size == im.logical)) {
        GLint unpack = integer(GL_PIXEL_UNPACK_BUFFER_BINDING);
        // A null pointer must mean empty storage, even if another upload has since bound a PBO.
        if (unpack)
            next_glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
        next_glTexImage2D(GL_TEXTURE_2D, 0, im.format, size.w, size.h, 0, im.layout, im.type, nullptr);
        if (unpack)
            next_glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
    }
    GLint width{}, height{};
    next_glGetTexLevelParameteriv(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH, &width);
    next_glGetTexLevelParameteriv(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT, &height);
    im.physical = {width, height};
    im.pending = false;
    if (previous != name)
        next_glBindTexture(GL_TEXTURE_2D, previous);
}
void beforeTextureWrite(GLenum t) {
    Context *c = state();
    if (!c || t != GL_TEXTURE_2D || !source.w)
        return;
    std::lock_guard<std::mutex> guard(c->objects->lock);
    finalize(*c, integer(GL_TEXTURE_BINDING_2D), false);
}
void Storage(GLenum t, GLsizei levels, GLenum f, GLsizei w, GLsizei h) {
    Context *c = state();
    Image im{{w, h}, {w, h}, f, 0, 0, true, true};
    if (c && t == GL_TEXTURE_2D && levels == 1 && !(intended(*c, {w, h}) == Size{w, h}) &&
        formatInfo(f, im.layout, im.type) && !integer(GL_PIXEL_UNPACK_BUFFER_BINDING)) {
        std::lock_guard<std::mutex> guard(c->objects->lock);
        const GLuint name = integer(GL_TEXTURE_BINDING_2D);
        finalize(*c, name, false);
        GLint immutable{};
        next_glGetTexParameteriv(t, GL_TEXTURE_IMMUTABLE_FORMAT, &immutable);
        if (name && !immutable) {
            next_glTexImage2D(t, 0, f, w, h, 0, im.layout, im.type, nullptr);
            c->objects->textures[name] = im;
            return;
        }
    }
    next_glTexStorage2D(t, levels, f, w, h);
}
void Image2D(GLenum t, GLint level, GLint f, GLsizei w, GLsizei h, GLint border, GLenum layout, GLenum type,
             const void *data) {
    beforeTextureWrite(t);
    next_glTexImage2D(t, level, f, w, h, border, layout, type, data);
    Context *c = state();
    if (!c || t != GL_TEXTURE_2D || !source.w)
        return;
    const GLuint name = integer(GL_TEXTURE_BINDING_2D);
    std::lock_guard<std::mutex> guard(c->objects->lock);
    GLint immutable{};
    next_glGetTexParameteriv(t, GL_TEXTURE_IMMUTABLE_FORMAT, &immutable);
    if (immutable)
        return;
    c->objects->textures.erase(name);
    GLenum base{}, element{};
    if (name && !level && !border && !data && !(intended(*c, {w, h}) == Size{w, h}) &&
        !integer(GL_PIXEL_UNPACK_BUFFER_BINDING) && formatInfo(f, base, element))
        c->objects->textures[name] = {{w, h}, {w, h}, static_cast<GLenum>(f), layout, type, false, true};
}
void GetTexParameter(GLenum t, GLenum key, GLint *value) {
    Context *c = state();
    if (c && t == GL_TEXTURE_2D &&
        (key == GL_TEXTURE_IMMUTABLE_FORMAT || key == GL_TEXTURE_IMMUTABLE_LEVELS)) {
        std::lock_guard<std::mutex> guard(c->objects->lock);
        auto it = c->objects->textures.find(integer(GL_TEXTURE_BINDING_2D));
        if (it != c->objects->textures.end() && it->second.pending && it->second.immutable) {
            *value = 1;
            return;
        }
    }
    next_glGetTexParameteriv(t, key, value);
}
int coord(int n, int from, int to) { return static_cast<int>(std::lround(double(n) * to / from)); }
Box scale(Box b, Size from, Size to) {
    if (!from.w || from == to)
        return b;
    int x = coord(b[0], from.w, to.w), y = coord(b[1], from.h, to.h);
    return {x, y, coord(b[0] + b[2], from.w, to.w) - x, coord(b[1] + b[3], from.h, to.h) - y};
}
void rect(decltype(&glViewport) fn, Box b) { fn(b[0], b[1], b[2], b[3]); }
const Attachment *get(const Context &c, GLuint fb, GLenum point) {
    auto it = c.fbos.find(fb);
    if (it == c.fbos.end())
        return nullptr;
    auto a = it->second.attachments.find(point);
    return a == it->second.attachments.end() ? nullptr : &a->second;
}
std::pair<Size, Size> dimensions(const Context &c, GLuint fb) {
    if (!fb && c.window && c.window->applied)
        return {originalWindow, requestedWindow};
    const Attachment *a = get(c, fb, GL_COLOR_ATTACHMENT0);
    if (!a)
        a = get(c, fb, GL_DEPTH_ATTACHMENT);
    return a ? std::make_pair(a->image.logical, a->image.physical) : std::pair<Size, Size>{};
}
void refresh(Context &c) {
    auto [from, to] = dimensions(c, c.draw);
    if (from == c.logical && to == c.physical)
        return;
    bool changed = !(c.logical == c.physical) || !(from == to);
    c.logical = from;
    c.physical = to;
    if (changed) {
        rect(next_glViewport, scale(c.viewport, from, to));
        rect(next_glScissor, scale(c.scissor, from, to));
    }
}
void BindFbo(GLenum t, GLuint name) {
    next_glBindFramebuffer(t, name);
    if (Context *c = state()) {
        if (t != GL_DRAW_FRAMEBUFFER)
            c->read = name;
        if (t != GL_READ_FRAMEBUFFER) {
            c->draw = name;
            refresh(*c);
        }
    }
}
void put(Context &c, GLenum t, GLenum point, Attachment a) {
    GLuint id = t == GL_READ_FRAMEBUFFER ? c.read : c.draw;
    if (!id)
        return;
    auto &slots = c.fbos[id].attachments;
    auto set = [&](GLenum p) {
        if (a.name)
            slots[p] = a;
        else
            slots.erase(p);
    };
    if (point == GL_DEPTH_STENCIL_ATTACHMENT) {
        set(GL_DEPTH_ATTACHMENT);
        set(GL_STENCIL_ATTACHMENT);
    } else
        set(point);
    if (c.draw == id)
        refresh(c);
}
void AttachTexture(GLenum t, GLenum point, GLenum kind, GLuint name, GLint level) {
    Context *c = state();
    Attachment a{name, true, {}, kind == GL_TEXTURE_2D && level == 0};
    if (c && name && kind == GL_TEXTURE_2D && level == 0 && source.w) {
        std::lock_guard<std::mutex> guard(c->objects->lock);
        finalize(*c, name, true);
        auto it = c->objects->textures.find(name);
        if (it != c->objects->textures.end())
            a.image = it->second;
    }
    next_glFramebufferTexture2D(t, point, kind, name, level);
    if (c)
        put(*c, t, point, a);
}
void BufferStorage(GLenum t, GLenum f, GLsizei w, GLsizei h) {
    Context *c = state();
    Size size = c ? intended(*c, {w, h}) : Size{w, h};
    next_glRenderbufferStorage(t, f, size.w, size.h);
    if (c && source.w) {
        std::lock_guard<std::mutex> guard(c->objects->lock);
        GLuint name = integer(GL_RENDERBUFFER_BINDING);
        if (size == Size{w, h})
            c->objects->buffers.erase(name);
        else {
            GLint width{}, height{};
            next_glGetRenderbufferParameteriv(t, GL_RENDERBUFFER_WIDTH, &width);
            next_glGetRenderbufferParameteriv(t, GL_RENDERBUFFER_HEIGHT, &height);
            c->objects->buffers[name] = {{w, h}, {width, height}, f};
        }
    }
}
void AttachBuffer(GLenum t, GLenum point, GLenum kind, GLuint name) {
    next_glFramebufferRenderbuffer(t, point, kind, name);
    if (Context *c = state()) {
        Attachment a{name, false, {}};
        std::lock_guard<std::mutex> guard(c->objects->lock);
        auto it = c->objects->buffers.find(name);
        if (it != c->objects->buffers.end())
            a.image = it->second;
        put(*c, t, point, a);
    }
}
void configureWindow(Context &c) {
    if (!c.window || c.window->applied || !requestedWindow.w || requestedWindow == originalWindow ||
        std::max(requestedWindow.w, requestedWindow.h) > c.limit || c.draw)
        return;
    Size box{c.viewport[2], c.viewport[3]};
    if (!(box == originalWindow))
        return;
    auto *win = c.window->native;
    if (ANativeWindow_setBuffersGeometry(win, requestedWindow.w, requestedWindow.h, 0) != 0)
        return;
    c.window->applied = true;
    refresh(c);
}
void boxes(bool viewport, GLint x, GLint y, GLsizei w, GLsizei h) {
    auto fn = viewport ? next_glViewport : next_glScissor;
    Box b{x, y, w, h};
    if (Context *c = state(); c && w >= 0 && h >= 0) {
        (viewport ? c->viewport : c->scissor) = b;
        if (viewport && !c->draw)
            configureWindow(*c);
        b = scale(b, c->logical, c->physical);
    }
    rect(fn, b);
}
void GetInteger(GLenum key, GLint *data) {
    Context *c = current.get();
    if (c && !(c->logical == c->physical) && (key == GL_VIEWPORT || key == GL_SCISSOR_BOX)) {
        const auto &box = key == GL_VIEWPORT ? c->viewport : c->scissor;
        std::copy(box.begin(), box.end(), data);
        return;
    }
    next_glGetIntegerv(key, data);
}
std::string label(GLuint tex, Size size) {
    return std::to_string(tex) + "@" + std::to_string(size.w) + "x" + std::to_string(size.h);
}
Size textureSize(GLuint name) {
    GLuint previous = integer(GL_TEXTURE_BINDING_2D);
    next_glBindTexture(GL_TEXTURE_2D, name);
    Size s;
    next_glGetTexLevelParameteriv(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH, &s.w);
    next_glGetTexLevelParameteriv(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT, &s.h);
    next_glBindTexture(GL_TEXTURE_2D, previous);
    return s;
}
Size attachmentSize(const Attachment &a) {
    if (!a.supported)
        return {};
    if (a.texture)
        return textureSize(a.name);
    GLint previous = integer(GL_RENDERBUFFER_BINDING);
    next_glBindRenderbuffer(GL_RENDERBUFFER, a.name);
    Size s;
    next_glGetRenderbufferParameteriv(GL_RENDERBUFFER, GL_RENDERBUFFER_WIDTH, &s.w);
    next_glGetRenderbufferParameteriv(GL_RENDERBUFFER, GL_RENDERBUFFER_HEIGHT, &s.h);
    next_glBindRenderbuffer(GL_RENDERBUFFER, previous);
    return s;
}
const std::vector<GLint> &samplerLocations(Context &c, GLuint program) {
    auto [entry, added] = c.samplers.try_emplace(program);
    if (!added)
        return entry->second;
    GLint count{}, length{};
    next_glGetProgramiv(program, GL_ACTIVE_UNIFORMS, &count);
    next_glGetProgramiv(program, GL_ACTIVE_UNIFORM_MAX_LENGTH, &length);
    std::vector<char> name(std::max(1, length));
    for (int i = 0; i < count; i++) {
        GLenum type{};
        GLint elements{};
        next_glGetActiveUniform(program, i, name.size(), nullptr, &elements, &type, name.data());
        if (type != GL_SAMPLER_2D)
            continue;
        std::string base(name.data());
        auto suffix = base.find("[0]");
        for (int j = 0; j < elements; j++) {
            std::string uniform = j && suffix != std::string::npos
                                      ? base.substr(0, suffix) + "[" + std::to_string(j) + "]"
                                      : base;
            GLint loc = next_glGetUniformLocation(program, uniform.c_str());
            if (loc >= 0)
                entry->second.push_back(loc);
        }
    }
    return entry->second;
}
PixelUniforms &pixelUniforms(Context &c, GLuint p) {
    auto [it, added] = c.pixelPrograms.try_emplace(p);
    auto &u = it->second;
    if (!added || !p)
        return u;
    GLint count{}, length{};
    next_glGetProgramiv(p, GL_ACTIVE_UNIFORMS, &count);
    next_glGetProgramiv(p, GL_ACTIVE_UNIFORM_MAX_LENGTH, &length);
    std::vector<char> name(std::max(1, length));
    std::map<std::string, GLint> textureSamplers, texelLocations;
    for (int i = 0; i < count; i++) {
        GLenum type{};
        GLint elements{};
        next_glGetActiveUniform(p, i, name.size(), nullptr, &elements, &type, name.data());
        std::string key(name.data());
        if (type == GL_SAMPLER_2D || type == GL_SAMPLER_2D_SHADOW)
            textureSamplers[key] = next_glGetUniformLocation(p, key.c_str());
        if (type == GL_UNSIGNED_INT_VEC2 && key == "_OutputSize")
            u.outputSize = next_glGetUniformLocation(p, key.c_str());
        if (type != GL_FLOAT_VEC4)
            continue;
        if (key == "_RCASParameters")
            u.rcas = true;
        auto loc = [&]() { return next_glGetUniformLocation(p, key.c_str()); };
        if (key == "_EASUParameters[0]") {
            u.easu = loc();
            u.easuCount = std::min(elements, 4);
        } else if (key == "_ScreenParams")
            u.vectors.emplace(loc(), PixelUniforms::Screen);
        else if (key == "_InvSize")
            u.vectors.emplace(loc(), PixelUniforms::InvSize);
        else if (key == "_DofBlurParams")
            u.vectors.emplace(loc(), PixelUniforms::Dof);
        else if (key.size() >= 10 && key.compare(key.size() - 10, 10, "_TexelSize") == 0) {
            GLint location = loc();
            if (location >= 0) {
                u.vectors.emplace(location, PixelUniforms::Texel);
                texelLocations[key.substr(0, key.size() - 10)] = location;
            }
        }
    }
    for (const auto &[name, location] : texelLocations) {
        auto sampler = textureSamplers.find(name);
        if (sampler != textureSamplers.end() && sampler->second >= 0)
            u.texelSamplers[location] = sampler->second;
    }
    u.vectors.erase(-1);
    return u;
}
Size fromFloats(float w, float h) {
    if (!(w >= 1 && w <= 65536 && h >= 1 && h <= 65536))
        return {};
    return {int(std::lround(w)), int(std::lround(h))};
}
void uniform4(GLint loc, GLsizei n, const GLfloat *values) {
    Context *c = current.get();
    if (c && c->enabled && target.w && (!(source == target) || !stageSizes.empty()) && loc >= 0 && n == 1 &&
        values) {
        auto &uniforms = pixelUniforms(*c, c->program);
        auto it = uniforms.vectors.find(loc);
        if (it != uniforms.vectors.end()) {
            const float *v = values;
            auto kind = it->second;
            Size old = kind == PixelUniforms::Screen  ? fromFloats(v[0], v[1])
                       : kind == PixelUniforms::Texel ? fromFloats(v[2], v[3])
                       : kind == PixelUniforms::InvSize
                           ? fromFloats(1.f / std::abs(v[0]), 1.f / std::abs(v[1]))
                           : fromFloats(1.f / std::abs(v[2]), 1.f / std::abs(v[3]));
            Size actual = intended(*c, old);
            if (kind == PixelUniforms::Texel && uniforms.texelSamplers.count(loc)) {
                if (old.w && !(old == actual))
                    uniforms.texelValues[loc] = {{v[0], v[1], v[2], v[3]}, old};
                else
                    uniforms.texelValues.erase(loc);
                next_glUniform4fv(loc, 1, values);
                return;
            }
            if (old.w && !(old == actual)) {
                GLfloat out[4]{};
                if (kind == PixelUniforms::Screen) {
                    out[0] = actual.w;
                    out[1] = actual.h;
                    out[2] = 1.f + 1.f / actual.w;
                    out[3] = 1.f + 1.f / actual.h;
                } else if (kind == PixelUniforms::Texel) {
                    out[0] = std::copysign(1.f / actual.w, v[0]);
                    out[1] = std::copysign(1.f / actual.h, v[1]);
                    out[2] = actual.w;
                    out[3] = actual.h;
                } else if (kind == PixelUniforms::InvSize) {
                    out[0] = std::copysign(1.f / actual.w, v[0]);
                    out[1] = std::copysign(1.f / actual.h, v[1]);
                    out[2] = v[2];
                    out[3] = v[3];
                } else {
                    out[0] = v[0];
                    out[1] = v[1];
                    out[2] = std::copysign(1.f / actual.w, v[2]);
                    out[3] = std::copysign(1.f / actual.h, v[3]);
                }
                next_glUniform4fv(loc, 1, out);
                return;
            }
        }
    }
    next_glUniform4fv(loc, n, values);
}
void updateTextureSteps(Context &c, PixelUniforms &uniforms) {
    if (uniforms.texelValues.empty())
        return;
    GLint previous = integer(GL_ACTIVE_TEXTURE);
    for (auto &[location, value] : uniforms.texelValues) {
        GLint unit{};
        next_glGetUniformiv(c.program, uniforms.texelSamplers.at(location), &unit);
        next_glActiveTexture(GL_TEXTURE0 + unit);
        GLuint name = integer(GL_TEXTURE_BINDING_2D);
        Size original = fromFloats(value.original[2], value.original[3]);
        Size actual = original;
        {
            std::lock_guard<std::mutex> guard(c.objects->lock);
            auto texture = c.objects->textures.find(name);
            if (texture != c.objects->textures.end() && texture->second.logical == original)
                actual = texture->second.physical;
        }
        if (actual == value.applied || !actual.w || !actual.h)
            continue;
        auto step = value.original;
        if (!(actual == original)) {
            step = {std::copysign(1.f / actual.w, step[0]), std::copysign(1.f / actual.h, step[1]),
                    static_cast<float>(actual.w), static_cast<float>(actual.h)};
        }
        next_glUniform4fv(location, 1, step.data());
        value.applied = actual;
    }
    next_glActiveTexture(previous);
}
void prepareDraw() {
    Context *c = current.get();
    if (!c || !c->enabled || !c->program || !source.w || (source == target && stageSizes.empty()))
        return;
    auto &uniforms = pixelUniforms(*c, c->program);
    updateTextureSteps(*c, uniforms);
    if (uniforms.easu < 0 && !uniforms.rcas)
        return;
    Box output = scale(c->viewport, c->logical, c->physical);
    if (output[2] <= 0 || output[3] <= 0)
        return;
    if (uniforms.outputSize >= 0)
        next_glUniform2ui(uniforms.outputSize, output[2], output[3]);
    if (uniforms.easu < 0)
        return;
    const auto &samplers = samplerLocations(*c, c->program);
    if (samplers.empty())
        return;
    GLint unit{};
    next_glGetUniformiv(c->program, samplers.front(), &unit);
    GLint previous = integer(GL_ACTIVE_TEXTURE);
    next_glActiveTexture(GL_TEXTURE0 + unit);
    GLint tex = integer(GL_TEXTURE_BINDING_2D);
    if (!tex) {
        next_glActiveTexture(previous);
        return;
    }
    Size in = textureSize(tex);
    next_glActiveTexture(previous);
    if (!in.w || !in.h)
        return;
    float sx = float(in.w) / output[2], sy = float(in.h) / output[3];
    float x = 1.f / in.w, y = 1.f / in.h;
    GLfloat params[] = {sx, sy, .5f * (sx - 1), .5f * (sy - 1), x, y, x, -y, -x, 2 * y, x, 2 * y, 0, 4 * y,
                        sx, sy};
    next_glUniform4fv(uniforms.easu, uniforms.easuCount, params);
}

void propagate(Context &c, const std::string &input, GLuint color, Size size) {
    if (size.w <= 0 || size.h <= 0)
        return;
    std::string path = input + " > " + label(color, size);
    if (c.draw == 0) {
        c.traceWindow = true;
        c.windowPath = path;
    } else if (color)
        c.paths[color] = path;
}
void observe(GLenum mode, GLsizei count) {
    Context *cp = state();
    if (!cp || (mode != GL_TRIANGLES && mode != GL_TRIANGLE_STRIP) || count < 3)
        return;
    Context &c = *cp;
    const auto *color = get(c, c.draw, GL_COLOR_ATTACHMENT0);
    const auto *depth = get(c, c.draw, GL_DEPTH_ATTACHMENT);
    Size logical{c.viewport[2], c.viewport[3]};
    if (c.viewport[0] || c.viewport[1] || logical.w <= 0 || logical.h <= 0)
        return;
    const Attachment *output = color ? color : depth;
    if (output && output->supported && !c.stageReports.count(logical) &&
        c.inspectedStages.emplace(c.draw, logical).second) {
        Box physical{};
        next_glGetIntegerv(GL_VIEWPORT, physical.data());
        Size storage = attachmentSize(*output);
        if (storage == Size{physical[2], physical[3]}) {
            c.stageReports.insert(logical);
            report("stage %dx%d texture=%dx%d viewport=%dx%d", logical.w, logical.h, storage.w, storage.h,
                   physical[2], physical[3]);
        }
    }
    if (logical.w <= logical.h || logical.h < 48)
        return;
    if (!c.draw && !c.candidates.empty() && c.eglSurface) {
        next_eglQuerySurface(c.display, c.eglSurface, EGL_WIDTH, &c.surface.w);
        next_eglQuerySurface(c.display, c.eglSurface, EGL_HEIGHT, &c.surface.h);
        if (c.surfaceReports.insert(c.surface).second)
            report("window source=%dx%d actual=%dx%d", logical.w, logical.h, c.surface.w, c.surface.h);
    }
    if (!c.upscaleReported && c.draw && c.program && !depth && pixelUniforms(c, c.program).easu >= 0) {
        report("upscale %dx%d", logical.w, logical.h);
        c.upscaleReported = true;
    }
    if (color && depth && logical.h >= 200 && c.candidates.insert(logical).second)
        report("depth-color draw %dx%d", logical.w, logical.h);
    if (!target.w || c.presented)
        return;
    bool selected =
        logical == source && color && color->texture && color->supported && depth && depth->supported;
    if (!selected && c.paths.empty())
        return;
    Box view;
    next_glGetIntegerv(GL_VIEWPORT, view.data());
    Size out{view[2], view[3]};
    bool composition = c.draw && logical == Size{c.logical.w, c.logical.h} && c.logical.w >= source.w &&
                       c.logical.h >= source.h;
    if ((c.draw && !composition && (out.w < target.w || out.h < target.h)) || view[0] || view[1])
        return;
    if (selected && out == target && count > 6 && next_glIsEnabled(GL_DEPTH_TEST) &&
        integer(GL_DEPTH_WRITEMASK)) {
        Size cw = attachmentSize(*color), dw = attachmentSize(*depth);
        if (cw == target && dw == target &&
            next_glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
            if (!c.measured) {
                report("draw source=%dx%d color=%dx%d depth=%dx%d viewport=%dx%d", source.w, source.h, cw.w,
                       cw.h, dw.w, dw.h, out.w, out.h);
                report("geometry texture=%u vertices=%d", color->name, count);
                c.measured = true;
            }
            c.paths[color->name] = label(color->name, cw);
        }
    }
    if (c.paths.empty() || (c.draw && (!color || !color->texture || !color->supported)))
        return;
    GLuint program = integer(GL_CURRENT_PROGRAM);
    if (!program)
        return;
    GLuint dst = color ? color->name : 0;
    GLint previous = integer(GL_ACTIVE_TEXTURE);
    for (GLint loc : samplerLocations(c, program)) {
        GLint unit{};
        next_glGetUniformiv(program, loc, &unit);
        next_glActiveTexture(GL_TEXTURE0 + unit);
        GLuint tex = integer(GL_TEXTURE_BINDING_2D);
        auto it = c.paths.find(tex);
        if (it == c.paths.end() || tex == dst)
            continue;
        Size sample = textureSize(tex);
        Size actual = dst ? attachmentSize(*color) : c.surface;
        if (sample.w <= 0 || sample.h <= 0 || !(actual == out))
            continue;
        if (!c.samplingReported) {
            report("sample texture=%u size=%dx%d viewport=%dx%d", tex, sample.w, sample.h, out.w, out.h);
            c.samplingReported = true;
        }
        if (it->second.size() < 700)
            propagate(c, it->second, dst, out);
        break;
    }
    next_glActiveTexture(previous);
}
void Blit(GLint x0, GLint y0, GLint x1, GLint y1, GLint u0, GLint v0, GLint u1, GLint v1, GLbitfield mask,
          GLenum filter) {
    Context *c = state();
    if (c) {
        auto [lo, hi] = dimensions(*c, c->read);
        if (lo.w && !(lo == hi)) {
            x0 = coord(x0, lo.w, hi.w);
            x1 = coord(x1, lo.w, hi.w);
            y0 = coord(y0, lo.h, hi.h);
            y1 = coord(y1, lo.h, hi.h);
        }
        lo = c->logical;
        hi = c->physical;
        if (lo.w && !(lo == hi)) {
            u0 = coord(u0, lo.w, hi.w);
            u1 = coord(u1, lo.w, hi.w);
            v0 = coord(v0, lo.h, hi.h);
            v1 = coord(v1, lo.h, hi.h);
        }
    }
    next_glBlitFramebuffer(x0, y0, x1, y1, u0, v0, u1, v1, mask, filter);
    if (!c || c->presented || c->paths.empty() || !(mask & GL_COLOR_BUFFER_BIT))
        return;
    const auto *a = get(*c, c->read, GL_COLOR_ATTACHMENT0);
    const auto *b = get(*c, c->draw, GL_COLOR_ATTACHMENT0);
    if (!a || !a->texture || !a->supported || (c->draw && (!b || !b->texture || !b->supported)))
        return;
    auto it = c->paths.find(a->name);
    if (it == c->paths.end())
        return;
    Size in = attachmentSize(*a), out = b ? attachmentSize(*b) : c->surface;
    if (x0 || y0 || u0 || v0 || !(Size{x1, y1} == in) || !(Size{u1, v1} == out) || it->second.size() > 700)
        return;
    propagate(*c, it->second, b ? b->name : 0, out);
}
void clearPath() {
    if (current && !current->presented) {
        if (!current->draw) {
            current->traceWindow = false;
            current->windowPath.clear();
        } else if (auto *a = get(*current, current->draw, GL_COLOR_ATTACHMENT0); a && a->texture)
            current->paths.erase(a->name);
    }
}
void swapped(EGLBoolean ok) {
    if (!ok || !current || current->presented)
        return;
    if (current->traceWindow) {
        report("present size=%dx%d path=%s", current->surface.w, current->surface.h,
               current->windowPath.c_str());
        current->presented = true;
    }
    current->traceWindow = false;
    current->paths.clear();
}
EGLBoolean MakeCurrent(EGLDisplay d, EGLSurface draw, EGLSurface read, EGLContext ctx) {
    EGLBoolean result = next_eglMakeCurrent(d, draw, read, ctx);
    if (result) {
        selectContext(ctx);
        if (current) {
            current->display = d;
            current->eglSurface = draw;
            std::lock_guard<std::mutex> guard(windowLock);
            auto it = windows.find(draw);
            current->window = it == windows.end() ? nullptr : it->second;
            if (current->initialized)
                refresh(*current);
        }
        if (current && draw) {
            next_eglQuerySurface(d, draw, EGL_WIDTH, &current->surface.w);
            next_eglQuerySurface(d, draw, EGL_HEIGHT, &current->surface.h);
        }
    }
    return result;
}
void readConfig() {
    const char *pkg = getprogname();
    if (!pkg || (strcmp(pkg, "com.miHoYo.GenshinImpact") && strcmp(pkg, "com.miHoYo.Yuanshen") &&
                 strcmp(pkg, "com.miHoYo.ys.bilibili")))
        return;
    char path[256];
    snprintf(path, sizeof(path), "/storage/emulated/%u/Android/data/%s/files/genshin-resolution.txt",
             getuid() / 100000, pkg);
    snprintf(reportPath, sizeof(reportPath),
             "/storage/emulated/%u/Android/data/%s/files/genshin-resolution-report.txt", getuid() / 100000,
             pkg);
    if (FILE *file = fopen(reportPath, "w"))
        fclose(file);
    if (FILE *file = fopen(path, "r")) {
        if (fscanf(file, "%d %d %d %d", &source.w, &source.h, &target.w, &target.h) != 4 || source.w <= 0 ||
            source.h <= 0 || target.w <= 0 || target.h <= 0) {
            source = {};
            target = {};
        }
        char kind[24];
        Size a, b;
        while (fscanf(file, "%23s %d %d %d %d", kind, &a.w, &a.h, &b.w, &b.h) == 5) {
            if (a.w <= 0 || a.h <= 0 || b.w <= 0 || b.h <= 0)
                continue;
            if (!strcmp(kind, "stage")) {
                stageSizes[source] = target;
                stageSizes[a] = b;
            }
            if (!strcmp(kind, "window")) {
                originalWindow = a;
                requestedWindow = b;
            }
        }
        fclose(file);
    }
}
using Damage = EGLBoolean (*)(EGLDisplay, EGLSurface, const EGLint *, EGLint);
Damage nextDamageKHR{}, nextDamageEXT{};
} // namespace
extern "C" __attribute__((visibility("default"))) void AndroidGLESLayer_Initialize(void *id, Next next) {
#define LOOKUP(name) next_##name = reinterpret_cast<decltype(next_##name)>(next(id, #name));
    GL_FUNCTIONS(LOOKUP)
#undef LOOKUP
    readConfig();
    report("GLES layer ready source=%dx%d target=%dx%d", source.w, source.h, target.w, target.h);
}
extern "C" __attribute__((visibility("default"))) Proc AndroidGLESLayer_GetProcAddress(const char *name,
                                                                                       Proc fn) {
    if (!fn)
        return nullptr;
#define USE(api, ...)                                                                                      \
    if (!strcmp(name, #api)) {                                                                             \
        next_##api = reinterpret_cast<decltype(next_##api)>(fn);                                           \
        return reinterpret_cast<Proc>(__VA_ARGS__);                                                        \
    }
    USE(
        eglCreateWindowSurface,
        +[](EGLDisplay d, EGLConfig config, EGLNativeWindowType w, const EGLint *attrs) {
            EGLSurface surface = next_eglCreateWindowSurface(d, config, w, attrs);
            if (surface && w && requestedWindow.w) {
                std::lock_guard<std::mutex> guard(windowLock);
                windows[surface] = std::make_shared<Window>(w);
            }
            return surface;
        })
    USE(
        eglDestroySurface, +[](EGLDisplay d, EGLSurface surface) {
            EGLBoolean ok = next_eglDestroySurface(d, surface);
            if (ok) {
                std::lock_guard<std::mutex> guard(windowLock);
                windows.erase(surface);
            }
            return ok;
        })
    USE(
        eglQuerySurface, +[](EGLDisplay d, EGLSurface surface, EGLint key, EGLint *out) {
            EGLBoolean ok = next_eglQuerySurface(d, surface, key, out);
            if (ok && requestedWindow.w && (key == EGL_WIDTH || key == EGL_HEIGHT)) {
                std::lock_guard<std::mutex> guard(windowLock);
                auto it = windows.find(surface);
                if (it != windows.end() && it->second->applied)
                    *out = key == EGL_WIDTH ? originalWindow.w : originalWindow.h;
            }
            return ok;
        })
    USE(eglMakeCurrent, MakeCurrent)
    USE(
        eglCreateContext, +[](EGLDisplay d, EGLConfig config, EGLContext shared, const EGLint *attrs) {
            EGLContext id = next_eglCreateContext(d, config, shared, attrs);
            if (id) {
                std::lock_guard<std::mutex> guard(contextsLock);
                auto c = std::make_shared<Context>();
                if (shared) {
                    auto &parent = contexts[shared];
                    if (!parent)
                        parent = std::make_shared<Context>();
                    c->objects = parent->objects;
                }
                contexts[id] = c;
            }
            return id;
        })
    USE(
        eglDestroyContext, +[](EGLDisplay d, EGLContext id) {
            EGLBoolean ok = next_eglDestroyContext(d, id);
            if (ok) {
                std::lock_guard<std::mutex> guard(contextsLock);
                contexts.erase(id);
            }
            return ok;
        })
    USE(
        eglSwapBuffers, +[](EGLDisplay d, EGLSurface s) {
            auto ok = next_eglSwapBuffers(d, s);
            swapped(ok);
            return ok;
        })
#define DAMAGE(ext)                                                                                        \
    if (!strcmp(name, "eglSwapBuffersWithDamage" #ext)) {                                                  \
        nextDamage##ext = reinterpret_cast<Damage>(fn);                                                    \
        return reinterpret_cast<Proc>(+[](EGLDisplay d, EGLSurface s, const EGLint *r, EGLint n) {         \
            auto ok = nextDamage##ext(d, s, r, n);                                                         \
            swapped(ok);                                                                                   \
            return ok;                                                                                     \
        });                                                                                                \
    }
    DAMAGE(KHR)
    DAMAGE(EXT) USE(glTexStorage2D, Storage) USE(glTexImage2D, Image2D)
        USE(glGetTexParameteriv, GetTexParameter) USE(
            glTexSubImage2D,
            +[](GLenum t, GLint l, GLint x, GLint y, GLsizei w, GLsizei h, GLenum f, GLenum ty,
                const void *p) {
                beforeTextureWrite(t);
                next_glTexSubImage2D(t, l, x, y, w, h, f, ty, p);
            })
            USE(
                glCopyTexSubImage2D,
                +[](GLenum t, GLint l, GLint a, GLint b, GLint x, GLint y, GLsizei w, GLsizei h) {
                    beforeTextureWrite(t);
                    next_glCopyTexSubImage2D(t, l, a, b, x, y, w, h);
                })
                USE(
                    glCopyTexImage2D,
                    +[](GLenum t, GLint l, GLenum f, GLint x, GLint y, GLsizei w, GLsizei h, GLint b) {
                        beforeTextureWrite(t);
                        next_glCopyTexImage2D(t, l, f, x, y, w, h, b);
                    })
                    USE(
                        glGenerateMipmap,
                        +[](GLenum t) {
                            beforeTextureWrite(t);
                            next_glGenerateMipmap(t);
                        })
                        USE(
                            glBindImageTexture,
                            +[](GLuint unit, GLuint name, GLint level, GLboolean layered, GLint layer,
                                GLenum access, GLenum f) {
                                if (auto *c = state(); c && source.w) {
                                    std::lock_guard<std::mutex> guard(c->objects->lock);
                                    finalize(*c, name, false);
                                }
                                next_glBindImageTexture(unit, name, level, layered, layer, access, f);
                            }) USE(glBindFramebuffer, BindFbo) USE(glFramebufferTexture2D,
                                                                   AttachTexture) USE(glRenderbufferStorage,
                                                                                      BufferStorage)
                            USE(glFramebufferRenderbuffer, AttachBuffer) USE(
                                glFramebufferTextureLayer,
                                +[](GLenum t, GLenum point, GLuint tex, GLint level, GLint layer) {
                                    next_glFramebufferTextureLayer(t, point, tex, level, layer);
                                    if (auto *c = state())
                                        put(*c, t, point, {tex, false, {}, false});
                                }) USE(glUniform4fv, uniform4)
                                USE(
                                    glUniform4f,
                                    +[](GLint loc, GLfloat x, GLfloat y, GLfloat z, GLfloat w) {
                                        GLfloat v[] = {x, y, z, w};
                                        uniform4(loc, 1, v);
                                    })
                                    USE(
                                        glUseProgram,
                                        +[](GLuint p) {
                                            next_glUseProgram(p);
                                            if (auto *c = state())
                                                c->program = p;
                                        }) USE(glGetIntegerv, GetInteger)
                                        USE(
                                            glViewport, +[](GLint x, GLint y, GLsizei w,
                                                            GLsizei h) { boxes(true, x, y, w, h); })
                                            USE(
                                                glScissor, +[](GLint x, GLint y, GLsizei w,
                                                               GLsizei h) { boxes(false, x, y, w, h); })
                                                USE(glBlitFramebuffer, Blit) USE(
                                                    glClear,
                                                    +[](GLbitfield bits) {
                                                        next_glClear(bits);
                                                        if (bits & GL_COLOR_BUFFER_BIT)
                                                            clearPath();
                                                    })
                                                    USE(
                                                        glClearBufferfv,
                                                        +[](GLenum b, GLint i, const GLfloat *v) {
                                                            next_glClearBufferfv(b, i, v);
                                                            if (b == GL_COLOR && !i)
                                                                clearPath();
                                                        })
                                                        USE(
                                                            glDeleteTextures,
                                                            +[](GLsizei n, const GLuint *ids) {
                                                                if (auto *c = state()) {
                                                                    std::lock_guard<std::mutex> guard(
                                                                        c->objects->lock);
                                                                    for (int i = 0; i < n; i++) {
                                                                        c->objects->textures.erase(ids[i]);
                                                                        c->paths.erase(ids[i]);
                                                                    }
                                                                }
                                                                next_glDeleteTextures(n, ids);
                                                            })
                                                            USE(
                                                                glDeleteRenderbuffers,
                                                                +[](GLsizei n, const GLuint *ids) {
                                                                    if (auto *c = state()) {
                                                                        std::lock_guard<std::mutex> guard(
                                                                            c->objects->lock);
                                                                        for (int i = 0; i < n; i++)
                                                                            c->objects->buffers.erase(
                                                                                ids[i]);
                                                                    }
                                                                    next_glDeleteRenderbuffers(n, ids);
                                                                })
                                                                USE(
                                                                    glDeleteFramebuffers,
                                                                    +[](GLsizei n, const GLuint *ids) {
                                                                        next_glDeleteFramebuffers(n, ids);
                                                                        if (auto *c = state()) {
                                                                            for (int i = 0; i < n; i++) {
                                                                                c->fbos.erase(ids[i]);
                                                                                auto it =
                                                                                    c->inspectedStages
                                                                                        .lower_bound(
                                                                                            {ids[i], {}});
                                                                                while (
                                                                                    it != c->inspectedStages
                                                                                              .end() &&
                                                                                    it->first == ids[i])
                                                                                    it = c->inspectedStages
                                                                                             .erase(it);
                                                                                if (c->draw == ids[i])
                                                                                    c->draw = 0;
                                                                                if (c->read == ids[i])
                                                                                    c->read = 0;
                                                                            }
                                                                            refresh(*c);
                                                                        }
                                                                    })
                                                                    USE(
                                                                        glDeleteProgram,
                                                                        +[](GLuint p) {
                                                                            if (current) {
                                                                                current->samplers.erase(p);
                                                                                current->pixelPrograms
                                                                                    .erase(p);
                                                                            }
                                                                            next_glDeleteProgram(p);
                                                                        })
                                                                        USE(
                                                                            glLinkProgram,
                                                                            +[](GLuint p) {
                                                                                if (current) {
                                                                                    current->samplers.erase(
                                                                                        p);
                                                                                    current->pixelPrograms
                                                                                        .erase(p);
                                                                                }
                                                                                next_glLinkProgram(p);
                                                                            })
#define DRAW(api, args, ...)                                                                               \
    USE(                                                                                                   \
        api, +[] args {                                                                                    \
            prepareDraw();                                                                                 \
            next_##api(__VA_ARGS__);                                                                       \
            observe(m, n);                                                                                 \
        })
                                                                            DRAW(glDrawElements,
                                                                                 (GLenum m, GLsizei n,
                                                                                  GLenum t, const void *p),
                                                                                 m, n, t,
                                                                                 p) DRAW(glDrawArrays,
                                                                                         (GLenum m,
                                                                                          GLint first,
                                                                                          GLsizei n),
                                                                                         m, first, n)
                                                                                DRAW(
                                                                                    glDrawElementsInstanced,
                                                                                    (GLenum m, GLsizei n,
                                                                                     GLenum t,
                                                                                     const void *p,
                                                                                     GLsizei inst),
                                                                                    m, n, t, p, inst)
                                                                                    DRAW(
                                                                                        glDrawArraysInstanced,
                                                                                        (GLenum m,
                                                                                         GLint first,
                                                                                         GLsizei n,
                                                                                         GLsizei inst),
                                                                                        m, first, n, inst)
                                                                                        DRAW(
                                                                                            glDrawRangeElements,
                                                                                            (GLenum m,
                                                                                             GLuint start,
                                                                                             GLuint end,
                                                                                             GLsizei n,
                                                                                             GLenum t,
                                                                                             const void *p),
                                                                                            m, start, end,
                                                                                            n, t,
                                                                                            p) return fn;
}
