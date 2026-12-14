#include <android/log.h>

#include "armbat/log.h"
#include <dlfcn.h>

#include <algorithm>
#include <atomic>
#include <array>
#include <cstddef>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>
#include <set>
#include <string>
#include <string_view>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include "armbat/a32_machine.h"
#include "armbat/guest_arena.h"
#include "armbat/guest_modules.h"
#include "armbat/hle.h"
#include "armbat/handles.h"
#include "armbat/lenix.h"
#include "armbat/stats.h"
#include "armbat/image_enhance.h"

// GLES is forwarded to the host driver. The guest address space is the
// arena and the arena is ordinary host memory, so a guest pointer is already a
// pointer the driver can read and write. Everything else has to be marshalled:
//
//   * EGL objects are 64-bit host pointers and live in the shared handle table,
//     so only plain ints cross the boundary here;
//   * pointers the driver hands back (glGetString, glGetVertexAttribPointerv)
//     are host pointers and have to become guest addresses;
//   * the version string carries the driver's ES 3.x surface because loaders
//     such as glad parse it to decide which entry points to fetch; the ES 3.0
//     core calls this container serves (texture storage, framebuffer ops,
//     glReadBuffer) are forwarded to the host driver, and anything an engine
//     resolves but never calls costs nothing;
//   * the extension list is still filtered, and the context itself is ES 3.0
//     (see docs/GLES-NOTES.md) unless debug.armbat.gles3=0, so
//     feature detection that goes through those paths keeps an engine on the
//     subset this container can serve.
//
// Every pointer that comes from the guest is range-checked against the arena
// with the size the driver is about to touch, so a bad guest pointer faults in
// the guest instead of taking the host process down.

namespace armbat {
namespace {

// The ES 3.0 entry points are exported by libGLESv3.so; libGLESv2.so carries the
// ES 2.0 set and, depending on the platform build, an incomplete copy of the 3.0
// one. Resolving through the ES 2.0 library alone left every 3.0 call null --
// glTexStorage2D, glBindSampler, glDrawBuffers, glMapBufferRange and the rest --
// and a null entry point is silently dropped by the handlers below. An engine on
// the 3.0 path then draws from textures that never received storage and presents
// a black frame with no error anywhere in the log. Both libraries are asked, the
// 3.0 one first.
void* GlSymbol(const char* name) {
    static void* es3 = dlopen("libGLESv3.so", RTLD_NOW | RTLD_LOCAL);
    static void* es2 = dlopen("libGLESv2.so", RTLD_NOW | RTLD_LOCAL);
    if (es3 != nullptr) {
        if (void* symbol = ::dlsym(es3, name)) {
            return symbol;
        }
    }
    if (es2 != nullptr) {
        if (void* symbol = ::dlsym(es2, name)) {
            return symbol;
        }
    }
    // A missing entry point used to be indistinguishable from a call that did
    // nothing, which is how the entire ES 3.0 surface stayed dead without a line
    // in the log. Say it once per name.
    static std::mutex reported_mutex;
    static std::set<std::string> reported;
    {
        const std::lock_guard lock(reported_mutex);
        if (reported.insert(name).second) {
            ARMBAT_LOG_WARN("Armbat", "gles: entry point %s is not on this driver", name);
        }
    }
    return nullptr;
}

template <typename Function>
Function Gl(const char* name) {
    return reinterpret_cast<Function>(GlSymbol(name));
}

// GLES 1.x entry points live in a different host library than the ES2 ones, and
// the fixed-function calls below exist only there. The guest asks EGL for a 1.0
// context, so the driver state those calls touch is the state its draw uses.
void* Gl1Symbol(const char* name) {
    static void* library = dlopen("libGLESv1_CM.so", RTLD_NOW | RTLD_LOCAL);
    if (library != nullptr) {
        if (void* symbol = ::dlsym(library, name)) {
            return symbol;
        }
    }
    // Same reasoning as above: an ES1 entry point the host library does not
    // export silently turns the call into a no-op, and the guest state that call
    // would have set never appears.
    static std::mutex reported_mutex;
    static std::set<std::string> reported;
    {
        const std::lock_guard lock(reported_mutex);
        if (reported.insert(name).second) {
            ARMBAT_LOG_WARN("Armbat", "gles: ES1 entry point %s is not on this driver", name);
        }
    }
    return nullptr;
}

template <typename Function>
Function Gl1(const char* name) {
    return reinterpret_cast<Function>(Gl1Symbol(name));
}

// Client version of the EGL context that is current on this thread, or 0 when
// EGL cannot say. The context is usually created by the guest's Java half,
// which talks to the host EGL directly, so the container never sees that
// eglCreateContext and cannot remember the version at creation time. A GLES 1.x
// context has neither shaders nor the ES2 entry points, and telling an engine
// that it has an ES 3 context sends it down a path the context cannot serve.
int CurrentContextVersion() {
    using GetCurrentDisplay = void* (*)(void);
    using GetCurrentContext = void* (*)(void);
    using QueryContext = int (*)(void*, void*, int, int*);
    static void* library = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
    if (library == nullptr) {
        return 0;
    }
    static const auto get_display =
        reinterpret_cast<GetCurrentDisplay>(::dlsym(library, "eglGetCurrentDisplay"));
    static const auto get_context =
        reinterpret_cast<GetCurrentContext>(::dlsym(library, "eglGetCurrentContext"));
    static const auto query_context =
        reinterpret_cast<QueryContext>(::dlsym(library, "eglQueryContext"));
    if (get_display == nullptr || get_context == nullptr || query_context == nullptr) {
        return 0;
    }
    void* display = get_display();
    void* context = get_context();
    int version = 0;
    if (display == nullptr || context == nullptr ||
        query_context(display, context, 0x3098 /* EGL_CONTEXT_CLIENT_VERSION */, &version) == 0) {
        return 0;
    }
    return version;
}

// The EGL context current on this thread, or null when EGL cannot say. The
// extension list belongs to a context, not to the process, so it is cached by
// this pointer: a process can hold contexts of different versions, and the
// guest asks index by index through glGetStringi.
void* CurrentEglContext() {
    using GetCurrentContext = void* (*)(void);
    static void* library = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
    if (library == nullptr) {
        return nullptr;
    }
    static const auto get_context =
        reinterpret_cast<GetCurrentContext>(::dlsym(library, "eglGetCurrentContext"));
    return get_context != nullptr ? get_context() : nullptr;
}

float FloatArg(HleCall& call, std::size_t index) {
    const std::uint32_t bits = call.Arg(index);
    float value = 0.0f;
    std::memcpy(&value, &bits, sizeof(value));
    return value;
}

// A guest range the driver is about to read or write. `valid` is false when the
// guest passed a non-null address whose range is not mapped: that is a guest
// bug, and calling the driver with it would be a host crash, so the call is
// skipped. A null address is a legitimate GL null argument.
struct Buffer {
    void* bytes = nullptr;
    bool valid = true;
};

Buffer GuestBuffer(HleCall& call, std::uint32_t address, std::size_t length) {
    if (address == 0) {
        return Buffer{nullptr, true};
    }
    std::byte* bytes = call.Mapped(address, length);
    return Buffer{bytes, bytes != nullptr};
}

void RejectBuffer(const char* name, std::uint32_t address, std::size_t length) {
    static std::atomic<int> reported{0};
    if (reported.fetch_add(1) < 32) {
        ARMBAT_LOG_WARN("Armbat",
                            "gles: %s got unmapped guest range 0x%08x+%zu", name, address,
                            length);
    }
}

// An engine that reflects a program it could not build passes handle 0 to the
// query calls. The driver answers an invalid handle with an error and leaves the
// out-parameters alone; an engine that then trusts an uninitialized count
// enumerates for millions of iterations, which is indistinguishable from a hang.
// Answering "nothing" keeps the failure cheap, and the call site is worth naming
// once because it means a shader did not come back from the driver.
bool MissingObject(HleCall& call, std::uint32_t handle, const char* function) {
    if (handle != 0) {
        return false;
    }
    static std::mutex seen_mutex;
    static std::set<std::string> seen;
    const std::lock_guard lock(seen_mutex);
    if (seen.insert(function).second) {
        ARMBAT_LOG_WARN("Armbat",
                            "gles: %s called on handle 0 (lr=0x%08x)", function,
                            call.Machine().Reg(14));
    }
    return true;
}

bool CheckBuffer(const char* name, std::uint32_t address, const Buffer& buffer,
                 std::size_t length) {
    if (buffer.valid) {
        return true;
    }
    RejectBuffer(name, address, length);
    return false;
}

// Arrays of names are required when the count is non-zero: the driver writes
// count entries, so a null pointer there is a guest bug rather than GL null.
bool RequireArray(const char* name, std::uint32_t address, const Buffer& buffer,
                  std::size_t length, int count) {
    if (count > 0 && buffer.bytes == nullptr) {
        RejectBuffer(name, address, length);
        return false;
    }
    return CheckBuffer(name, address, buffer, length);
}

// The attachments of an invalidation the container is willing to pass on: depth
// and stencil, never colour. See the note at glInvalidateFramebuffer below.
int KeepDepthStencil(const unsigned int* listed, int count, unsigned int* kept) {
    int kept_count = 0;
    for (int i = 0; i < count; ++i) {
        const unsigned int attachment = listed[i];
        if (attachment == 0x8D00u /* GL_DEPTH_ATTACHMENT */ ||
            attachment == 0x8D20u /* GL_STENCIL_ATTACHMENT */ ||
            attachment == 0x821Au /* GL_DEPTH_STENCIL_ATTACHMENT */) {
            kept[kept_count++] = attachment;
        }
    }
    return kept_count;
}

// The framebuffer the guest believes it is drawing into. Zero is its window,
// which the container may be standing in for with a frame of its own -- and
// which it may be rasterising at a fraction of the window's size when the
// picture is upscaled. The driver binding is not asked: the container rebinds
// the window to its own frame without the guest ever seeing it.
thread_local unsigned t_guest_framebuffer = 0;

// A window coordinate, and a window length, as they land in a frame that covers
// only `scale` of the window. The length never collapses to nothing, and an
// offset rounds to the pixel the guest meant.
int ScaledOffset(int value, float scale) {
    return static_cast<int>(std::lround(static_cast<float>(value) * scale));
}

int ScaledLength(int value, float scale) {
    return std::max(1, static_cast<int>(std::lround(static_cast<float>(value) * scale)));
}

// The factor a rectangle given in window pixels has to be multiplied by before
// it is handed to the driver. A rectangle inside a target of the guest's own is
// already in the pixels that target has; only the window is ever reduced.
float WindowScaleFactor() {
    return t_guest_framebuffer == 0 ? image::WindowScale() : 1.0f;
}

std::uint32_t GuestAddress(GuestArena& arena, const void* pointer) {
    const auto base = reinterpret_cast<std::uintptr_t>(arena.Base());
    const auto value = reinterpret_cast<std::uintptr_t>(pointer);
    if (value < base || value - base >= arena.Size()) {
        return 0;
    }
    return static_cast<std::uint32_t>(value - base);
}

// Um argumento que é um offset dentro de um buffer ligado, não um ponteiro.
//
// A API guarda esse inteiro num `const void*` e o repassa intacto: com um
// GL_PIXEL_UNPACK_BUFFER (ou um ARRAY_BUFFER) ligado, quem lê o valor é o
// driver, e o valor é o byte de início dentro do buffer. Entregá-lo assim é
// seguro porque o glBindBuffer do guest também é repassado ao driver e a
// ligação real é lida de volta (SetTrackedBinding): o mesmo buffer está ligado
// dos dois lados. Código que precisa dos bytes na CPU tem de recusar a chamada
// (ver UploadPixels::cpu); este número nunca é desreferenciado aqui.
void* BufferOffsetValue(std::uint32_t offset) {
    return reinterpret_cast<void*>(static_cast<std::uintptr_t>(offset));
}

// GLES 2.0 attribute list pointers are byte offsets into the bound buffer when
// one is bound and guest addresses otherwise.
void* OffsetOrPointer(HleCall& call, std::uint32_t address, std::uint32_t buffer,
                      std::size_t length, const char* name, bool* ok) {
    *ok = true;
    if (buffer != 0) {
        return BufferOffsetValue(address);
    }
    const Buffer range = GuestBuffer(call, address, length);
    *ok = CheckBuffer(name, address, range, length);
    return range.bytes;
}

// A fixed-function array argument (a matrix, a fog or material colour). Unlike a
// vertex array this is always guest memory and never a buffer offset, and the
// driver dereferences it immediately, so a null or unmapped range is refused
// instead of handed to the host.
template <typename Element, std::size_t Count>
const Element* ArrayArg(HleCall& call, std::uint32_t address, const char* name) {
    const std::size_t length = Count * sizeof(Element);
    const Buffer range = GuestBuffer(call, address, length);
    if (range.bytes == nullptr) {
        RejectBuffer(name, address, length);
        return nullptr;
    }
    return static_cast<const Element*>(range.bytes);
}

// A query out-parameter. The driver writes as many elements as the pname
// decides, so the caller maps the widest answer that pname can produce and the
// range check has to cover exactly that; a shorter mapping lets the driver write
// past the guest buffer that was checked.
template <typename Element>
Element* QueryArg(HleCall& call, std::uint32_t address, std::size_t count, const char* name) {
    const std::size_t length = count * sizeof(Element);
    Element* out = reinterpret_cast<Element*>(call.Mapped(address, length));
    if (out == nullptr) {
        RejectBuffer(name, address, length);
    }
    return out;
}

// Bytes per pixel of a client texture / readback buffer, or 0 for a format the
// helper does not know. A zero makes the caller skip the range check, so the
// table has to cover the ES 3.0 formats as well as the ES 2.0 ones.
std::size_t PixelSize(unsigned format, unsigned type) {
    // Types that pack a whole pixel into one element; the format does not add
    // components on top of them.
    switch (type) {
        case 0x8363:  // GL_UNSIGNED_SHORT_5_6_5
        case 0x8033:  // GL_UNSIGNED_SHORT_4_4_4_4
        case 0x8034:  // GL_UNSIGNED_SHORT_5_5_5_1
            return 2;
        case 0x8368:  // GL_UNSIGNED_INT_2_10_10_10_REV
        case 0x84fa:  // GL_UNSIGNED_INT_24_8
        case 0x8c3b:  // GL_UNSIGNED_INT_10F_11F_11F_REV
        case 0x8c3e:  // GL_UNSIGNED_INT_5_9_9_9_REV
            return 4;
        case 0x8dad:  // GL_FLOAT_32_UNSIGNED_INT_24_8_REV
            return 8;
        default:
            break;
    }
    std::size_t components = 0;
    switch (format) {
        case 0x1903:  // GL_RED
        case 0x8d94:  // GL_RED_INTEGER
            components = 1;
            break;
        case 0x8227:  // GL_RG
        case 0x8228:  // GL_RG_INTEGER
            components = 2;
            break;
        case 0x1907:  // GL_RGB
        case 0x8d98:  // GL_RGB_INTEGER
            components = 3;
            break;
        case 0x1908:  // GL_RGBA
        case 0x8d99:  // GL_RGBA_INTEGER
            components = 4;
            break;
        case 0x190a:  // GL_LUMINANCE_ALPHA
            components = 2;
            break;
        case 0x1909:  // GL_LUMINANCE
        case 0x1906:  // GL_ALPHA
        case 0x1902:  // GL_DEPTH_COMPONENT
        case 0x84f9:  // GL_DEPTH_STENCIL
            components = 1;
            break;
        default:
            return 0;
    }
    std::size_t element = 0;
    switch (type) {
        case 0x1400:  // GL_BYTE
        case 0x1401:  // GL_UNSIGNED_BYTE
            element = 1;
            break;
        case 0x1402:  // GL_SHORT
        case 0x1403:  // GL_UNSIGNED_SHORT
        case 0x140b:  // GL_HALF_FLOAT
        case 0x8d61:  // GL_HALF_FLOAT_OES
            element = 2;
            break;
        case 0x1404:  // GL_INT
        case 0x1405:  // GL_UNSIGNED_INT
        case 0x1406:  // GL_FLOAT
            element = 4;
            break;
        default:
            return 0;
    }
    return components * element;
}

// Where the image sits inside the guest buffer the driver is about to read or
// write. GL_UNPACK_ROW_LENGTH and the skip values move it: a row can be longer
// than the image is wide and the first pixel can start several rows into the
// pointer. Ignoring them makes the check either too short -- the driver reads
// past the checked range -- or too long, and a valid call is refused.
std::size_t ImageSize(unsigned width, unsigned height, unsigned format, unsigned type,
                      int alignment, int row_length = 0, int skip_rows = 0,
                      int skip_pixels = 0) {
    const std::size_t pixel = PixelSize(format, type);
    if (pixel == 0 || width == 0 || height == 0) {
        return 0;
    }
    const std::size_t align = static_cast<std::size_t>(alignment > 0 ? alignment : 1);
    const std::size_t stride =
        static_cast<std::size_t>(row_length > 0 ? row_length : static_cast<int>(width));
    std::size_t row = stride * pixel;
    row = (row + align - 1) / align * align;
    const std::size_t first_row = static_cast<std::size_t>(skip_rows > 0 ? skip_rows : 0);
    const std::size_t first_column =
        static_cast<std::size_t>(skip_pixels > 0 ? skip_pixels : 0);
    const std::size_t first = first_row * row + first_column * pixel;
    return first + static_cast<std::size_t>(height - 1) * row +
           static_cast<std::size_t>(width) * pixel;
}

// The same for a 3D upload: images are padded to GL_UNPACK_IMAGE_HEIGHT rows and
// GL_UNPACK_SKIP_IMAGES of them can precede the first image.
std::size_t ImageSize3D(unsigned width, unsigned height, unsigned depth, unsigned format,
                        unsigned type, int alignment, int row_length, int skip_rows,
                        int skip_pixels, int image_height, int skip_images) {
    const std::size_t slice =
        ImageSize(width, height, format, type, alignment, row_length, skip_rows, skip_pixels);
    if (slice == 0 || depth == 0) {
        return 0;
    }
    const std::size_t pixel = PixelSize(format, type);
    const std::size_t align = static_cast<std::size_t>(alignment > 0 ? alignment : 1);
    const std::size_t stride =
        static_cast<std::size_t>(row_length > 0 ? row_length : static_cast<int>(width));
    std::size_t row = stride * pixel;
    row = (row + align - 1) / align * align;
    const std::size_t rows =
        static_cast<std::size_t>(image_height > 0 ? image_height : static_cast<int>(height));
    const std::size_t image = rows * row;
    const std::size_t first =
        static_cast<std::size_t>(skip_images > 0 ? skip_images : 0) * image;
    return first + slice + static_cast<std::size_t>(depth - 1) * image;
}

// How many elements glGet* writes for this pname. Multi-value state is the
// exception; most queries write one value. A multi-value pname missing from this
// table makes the range check too short and the driver then writes past the
// guest buffer that was checked, so the table has to cover every ES 2.0/3.0
// query that answers with more than one element.
std::size_t ValueCount(unsigned pname) {
    switch (pname) {
        // The fixed-function pipeline answers this query with its matrices, and
        // a matrix is the longest answer any glGet* gives: sixteen elements
        // written into a cell checked for one is sixty bytes past the buffer.
        // glGetFloatv(GL_MODELVIEW_MATRIX) is how an ES 1.x renderer reads its
        // transform back, so this is the common path and not a corner of it.
        case 0x0ba6:  // GL_MODELVIEW_MATRIX
        case 0x0ba7:  // GL_PROJECTION_MATRIX
        case 0x0ba8:  // GL_TEXTURE_MATRIX
        case 0x898d:  // GL_MODELVIEW_MATRIX_FLOAT_AS_INT_BITS_OES
        case 0x898e:  // GL_PROJECTION_MATRIX_FLOAT_AS_INT_BITS_OES
        case 0x898f:  // GL_TEXTURE_MATRIX_FLOAT_AS_INT_BITS_OES
            return 16;
        case 0x92be:  // GL_PRIMITIVE_BOUNDING_BOX
            return 8;
        case 0x0ba2:  // GL_VIEWPORT
        case 0x0c10:  // GL_SCISSOR_BOX
        case 0x0c22:  // GL_COLOR_CLEAR_VALUE
        case 0x0c23:  // GL_COLOR_WRITEMASK
        case 0x8005:  // GL_BLEND_COLOR
        case 0x0b00:  // GL_CURRENT_COLOR
        case 0x0b03:  // GL_CURRENT_TEXTURE_COORDS
        case 0x0b53:  // GL_LIGHT_MODEL_AMBIENT
        case 0x0b66:  // GL_FOG_COLOR
            return 4;
        case 0x0b02:  // GL_CURRENT_NORMAL
        case 0x8129:  // GL_POINT_DISTANCE_ATTENUATION
        case 0x91be:  // GL_MAX_COMPUTE_WORK_GROUP_COUNT
        case 0x91bf:  // GL_MAX_COMPUTE_WORK_GROUP_SIZE
            return 3;
        case 0x0b70:  // GL_DEPTH_RANGE
        case 0x0b12:  // GL_SMOOTH_POINT_SIZE_RANGE
        case 0x0b22:  // GL_SMOOTH_LINE_WIDTH_RANGE
        case 0x0d3a:  // GL_MAX_VIEWPORT_DIMS
        case 0x846d:  // GL_ALIASED_POINT_SIZE_RANGE
        case 0x846e:  // GL_ALIASED_LINE_WIDTH_RANGE
            return 2;
        default:
            return 1;
    }
}

// glGetFixedv answers a matrix as 16 elements and every colour, position, plane
// and env parameter as at most 4. A shorter mapping would let the driver write
// past the guest buffer that was checked.
std::size_t FixedQueryCount(unsigned pname) {
    switch (pname) {
        case 0x0ba6:  // GL_MODELVIEW_MATRIX
        case 0x0ba7:  // GL_PROJECTION_MATRIX
        case 0x0ba8:  // GL_TEXTURE_MATRIX
        // Neither of the next four is specified for this entry point:
        // OES_matrix_get names its three matrices for GetIntegerv, and
        // GL_PRIMITIVE_BOUNDING_BOX belongs to ES 3.2, which cannot share a
        // context with an ES1 call. A conformant driver answers INVALID_ENUM
        // and writes nothing. They are named anyway because everywhere else a
        // name missing from this table only asks for more room than the answer
        // needs, which costs nothing, while these four answer with more than
        // the default four and so asked for less: the one direction that lets
        // the driver write past the range that was checked.
        case 0x898d:  // GL_MODELVIEW_MATRIX_FLOAT_AS_INT_BITS_OES
        case 0x898e:  // GL_PROJECTION_MATRIX_FLOAT_AS_INT_BITS_OES
        case 0x898f:  // GL_TEXTURE_MATRIX_FLOAT_AS_INT_BITS_OES
            return 16;
        case 0x92be:  // GL_PRIMITIVE_BOUNDING_BOX
            return 8;
        // 0x0b70 is GL_DEPTH_RANGE. The table reached it through a 0x0b11
        // labelled GL_DEPTH_RANGE, which is really GL_POINT_SIZE, so the range
        // itself fell to the default and was asked for four.
        case 0x0b70:  // GL_DEPTH_RANGE
        case 0x0b12:  // GL_SMOOTH_POINT_SIZE_RANGE
        case 0x0b22:  // GL_SMOOTH_LINE_WIDTH_RANGE
        case 0x846d:  // GL_ALIASED_POINT_SIZE_RANGE
        case 0x846e:  // GL_ALIASED_LINE_WIDTH_RANGE
            return 2;
        case 0x0b02:  // GL_CURRENT_NORMAL
        case 0x8129:  // GL_POINT_DISTANCE_ATTENUATION
            return 3;
        // Both answer with a single element, and both were asked for more:
        // GL_POINT_SIZE for two, under the comment above, and
        // GL_MATRIX_PALETTE_OES -- the enable bit of OES_matrix_palette rather
        // than a matrix -- for sixteen. Over-asking overran nothing here,
        // because this table's default is longer and not shorter, but a guest
        // whose cell ends the mapping had the query refused instead of served.
        case 0x0b11:  // GL_POINT_SIZE
        case 0x8840:  // GL_MATRIX_PALETTE_OES
            return 1;
        default:
            return 4;
    }
}

// ETC1 is advertised to the guest unconditionally, and the extension spec
// requires the format in both GL_NUM_COMPRESSED_TEXTURE_FORMATS and
// GL_COMPRESSED_TEXTURE_FORMATS. A driver that does not list it would otherwise
// answer with a list that contradicts the extension string the guest was just
// given, and a guest that cross-checks the two skips the pages it was told it
// could upload.
constexpr unsigned kEtc1Format = 0x8d64;  // GL_ETC1_RGB8_OES

// One cap for the count, for the guest buffer sizing and for the append below.
// The three used to read different limits, so a driver listing a full table
// could be told "65 formats" while the list it then filled held 64.
constexpr int kMaxCompressedFormats = 64;

// Above this the driver's list is not read at all: the temporary buffer would be
// sized from a number no real driver produces, and a wrong number would have the
// host call write past whatever was allocated.
constexpr int kMaxDriverFormats = 1024;

// A driver error the container caused itself, held until the guest asks. Objects
// of this live in GlesState, one per context, because the host error state is per
// context as well.
struct PendingGlError {
    std::atomic<unsigned int> value{0};
};

// These two queries are the container's own. Whatever the driver reports for one
// of them must not be picked up by the guest: a query that fails without a
// current host context leaves an error, and the guest reads it as the answer to
// its own glGetError, which makes a perfectly good draw call look broken.
//
// Taking it away is not enough either: the guest may have an error of its own
// waiting, and glGetError has no way to put one back. So the container keeps an
// error of its own instead. Whatever this code pulls out of the driver is held
// aside, and the guest's glGetError answer is the older of the two -- the error
// the guest earned keeps its place, and the container's own probe is never
// visible to it.
void StashHostError(PendingGlError& pending) {
    const auto take_error = Gl<unsigned int (*)(void)>("glGetError");
    if (take_error == nullptr) {
        return;
    }
    const unsigned int error = take_error();
    if (error == 0) {
        return;
    }
    unsigned int expected = 0;
    pending.value.compare_exchange_strong(expected, error);
}

// The driver's own count, left exactly as the driver reports it: the list below
// is read into a buffer sized from it, so the host call never writes more
// entries than the buffer holds. The caller compares it with kMaxDriverFormats
// before it allocates anything.
int DriverCompressedFormatCountRaw(PendingGlError& pending) {
    const auto get_integer = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
    if (get_integer == nullptr) {
        return 0;
    }
    int count = 0;
    get_integer(0x86a2 /* GL_NUM_COMPRESSED_TEXTURE_FORMATS */, &count);
    StashHostError(pending);
    return count > 0 ? count : 0;
}

// The driver's list, read into a buffer sized from its own count. Handing the
// host call a fixed 64-entry array is an overflow the moment a driver lists
// more; the caller decides how many of these entries the guest may see.
std::vector<int> DriverCompressedFormats(PendingGlError& pending, int raw) {
    std::vector<int> formats(static_cast<std::size_t>(raw), 0);
    if (raw <= 0) {
        return formats;
    }
    const auto get_integer = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
    if (get_integer == nullptr) {
        formats.clear();
        return formats;
    }
    get_integer(0x86a3 /* GL_COMPRESSED_TEXTURE_FORMATS */, formats.data());
    StashHostError(pending);
    return formats;
}

// The one list the guest is ever shown. ETC1 goes in first and cannot be pushed
// out by the cap, because the container serves it in software on any driver:
// listing it here is what makes the advertised extension string true. The count
// returned by GL_NUM_COMPRESSED_TEXTURE_FORMATS and the entries written by
// GL_COMPRESSED_TEXTURE_FORMATS both come from this vector, so the two answers
// cannot disagree -- a guest that cross-checked them used to find the extension
// present and the format missing whenever the driver's own table was full.
std::vector<int> AdvertisedCompressedFormats(PendingGlError& pending) {
    std::vector<int> out;
    out.reserve(kMaxCompressedFormats);
    out.push_back(static_cast<int>(kEtc1Format));
    const int raw = DriverCompressedFormatCountRaw(pending);
    if (raw > 0 && raw <= kMaxDriverFormats) {
        for (const int format : DriverCompressedFormats(pending, raw)) {
            if (static_cast<unsigned>(format) == kEtc1Format) {
                continue;
            }
            if (static_cast<int>(out.size()) >= kMaxCompressedFormats) {
                break;
            }
            out.push_back(format);
        }
    }
    // A driver that claims more entries than the bounded buffer above can hold
    // is not queried at all: the guest then sees only the format this container
    // decodes itself, which is honest and cannot overrun anything.
    return out;
}

int AdvertisedCompressedFormatCount(PendingGlError& pending) {
    return static_cast<int>(AdvertisedCompressedFormats(pending).size());
}

// The format lists have no fixed length: the driver answers how many entries it
// has, and the guest's buffer is sized from that same number. The number is
// capped so a broken answer cannot ask for an unbounded check.
std::size_t ValueCountQuery(PendingGlError& pending, unsigned pname) {
    unsigned int count_name = 0;
    switch (pname) {
        case 0x86a3: {  // GL_COMPRESSED_TEXTURE_FORMATS
            return static_cast<std::size_t>(AdvertisedCompressedFormatCount(pending));
        }
        case 0x87ff:  // GL_PROGRAM_BINARY_FORMATS
            count_name = 0x87fe;  // GL_NUM_PROGRAM_BINARY_FORMATS
            break;
        case 0x8df8:  // GL_SHADER_BINARY_FORMATS
            count_name = 0x8df9;  // GL_NUM_SHADER_BINARY_FORMATS
            break;
        default:
            return ValueCount(pname);
    }
    const auto get_integer = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
    if (get_integer == nullptr) {
        return 0;
    }
    int count = 0;
    get_integer(count_name, &count);
    StashHostError(pending);
    if (count <= 0) {
        return 0;
    }
    return count > 64 ? 64u : static_cast<std::size_t>(count);
}

std::size_t IndexSize(unsigned type) {
    switch (type) {
        case 0x1401:  // GL_UNSIGNED_BYTE
            return 1;
        case 0x1403:  // GL_UNSIGNED_SHORT
            return 2;
        case 0x1405:  // GL_UNSIGNED_INT
            return 4;
        default:
            return 0;
    }
}

// Per-container GL state. The bindings drive the offset/pointer decision for the
// vertex and index calls, the string cache exists because the driver's strings
// live on the host and the guest needs a stable copy in its own address space.
// Keeping both here means a second container in the same process never sees the
// previous container's cells or bindings.
struct StringCell {
    std::uint32_t address = 0;
    std::string text;
};

struct GlesState {
    std::mutex mutex;
    // Driver errors the container caused while answering the guest: the guest's
    // own pending error keeps precedence, see StashHostError.
    PendingGlError pending_error;
    std::unordered_map<unsigned int, StringCell> strings;
    std::unordered_map<unsigned long long, StringCell> indexed_strings;
    std::uint32_t array_buffer = 0;
    std::uint32_t element_buffer = 0;
    // A bound pixel buffer turns the pixels argument into an offset, so the two
    // have to be told apart before anything is range-checked.
    std::uint32_t unpack_buffer = 0;  // GL_PIXEL_UNPACK_BUFFER
    std::uint32_t pack_buffer = 0;    // GL_PIXEL_PACK_BUFFER
    int unpack_alignment = 4;
    int pack_alignment = 4;
    // Pixel store state that moves the first pixel of an image away from the
    // pointer: a row length longer than the image, skipped rows, pixels and
    // images. ES 3.0 engines set them for atlas sub-uploads.
    int unpack_row_length = 0;
    int unpack_skip_rows = 0;
    int unpack_skip_pixels = 0;
    int unpack_image_height = 0;
    int unpack_skip_images = 0;
    int pack_row_length = 0;
    int pack_skip_rows = 0;
    int pack_skip_pixels = 0;
    // A glMapBufferRange range held in a staging cell in the HLE data area,
    // because the driver's own mapping is host memory the guest cannot address.
    // Ranges are identified by the buffer object: an engine maps several buffers
    // through one target (GL_COPY_WRITE_BUFFER is its staging path) and every one
    // of them stays mapped until its own unmap, so a table keyed by target throws
    // away the range that was mapped first.
    struct Mapping {
        std::uint32_t cell = 0;
        std::intptr_t offset = 0;
        std::intptr_t length = 0;
        std::uint32_t buffer = 0;
        unsigned int target = 0;
        bool writable = false;
    };
    // Keyed by buffer object.
    std::unordered_map<unsigned int, Mapping> mappings;
    // Every binding the driver reports, by target. The four named fields above
    // are the hot paths; a target the container has no field for still has to be
    // known, because a mapped range is looked up by the buffer bound to its
    // target when the guest unmaps it. Both are written only through
    // SetTrackedBinding, so they cannot disagree.
    std::unordered_map<unsigned int, unsigned int> bindings;
    // Client-side vertex arrays: the driver dereferences these only at the draw
    // that reads them, so the range has to be checked there, not at the call
    // that sets the pointer.
    struct ClientArray {
        bool enabled = false;
        std::uint32_t pointer = 0;
        unsigned int buffer = 0;  // non-zero: the pointer is an offset and the data is safe
        int size = 4;
        unsigned int type = 0x1406;  // GL_FLOAT
        int stride = 0;
    };
    std::array<ClientArray, 16> attribs{};
    ClientArray legacy_vertex;
    ClientArray legacy_color;
    ClientArray legacy_normal;
    ClientArray legacy_texcoord;
    // How many of the arrays above a draw must validate. The draw path reads
    // this once instead of taking the state lock and walking twenty entries; a
    // state call recounts it, so a missed update cannot hide an array.
    std::atomic<unsigned> client_arrays{0};
    // Largest index value an element buffer holds, per index width: a draw with
    // client arrays has no other way to know how far the arrays are read.
    struct IndexMax {
        std::uint32_t bytes = 0;
        std::uint32_t shorts = 0;
        std::uint32_t words = 0;
    };
    std::unordered_map<unsigned int, IndexMax> index_max;
};

// Pixel store state, copied out under the state lock so a call site can compute
// a buffer layout without holding it.
struct PixelStore {
    int alignment = 4;
    int row_length = 0;
    int skip_rows = 0;
    int skip_pixels = 0;
    int image_height = 0;
    int skip_images = 0;
};

PixelStore UnpackStoreLocked(const GlesState& state) {
    PixelStore store;
    store.alignment = state.unpack_alignment;
    store.row_length = state.unpack_row_length;
    store.skip_rows = state.unpack_skip_rows;
    store.skip_pixels = state.unpack_skip_pixels;
    store.image_height = state.unpack_image_height;
    store.skip_images = state.unpack_skip_images;
    return store;
}

PixelStore PackStoreLocked(const GlesState& state) {
    PixelStore store;
    store.alignment = state.pack_alignment;
    store.row_length = state.pack_row_length;
    store.skip_rows = state.pack_skip_rows;
    store.skip_pixels = state.pack_skip_pixels;
    return store;
}

// Largest upload the container copies through the data area. Staging is the
// fallback for a range that is not entirely mapped, not the normal path.
constexpr std::size_t kMaxStagedBytes = 32u << 20;

// The driver reads guest pixels through the fastmem view, so a range that is not
// entirely mapped must not reach it: the read would run past the mapping and
// take the host process down. The image itself can still be valid -- an engine
// uploads a sub-rectangle of an atlas, or the tail of a buffer it allocated
// flat -- so the mapped bytes are copied into a staging block and the rest is
// zeroed instead of dropping the upload.
// A copy of a guest image in the layout the driver assumes by default: rows
// packed at width * pixel bytes, no skip and no padding.
//
// The guest's unpack parameters decide where an image really starts in its
// buffer -- GL_UNPACK_ROW_LENGTH and GL_UNPACK_SKIP_PIXELS are how an engine
// uploads a sub-rectangle of an atlas. When the range can be handed to the
// driver untouched those parameters describe it correctly and nothing has to be
// done. When it cannot, the copy below applies them, and the driver must then
// *not* apply them again: doing so shifted the image by a row and a few pixels,
// which is how a glyph atlas ended up sampling the wrong texels and drew
// Minecraft's entire interface as flat rectangles.
const void* ImagePixels(HleRegistry& registry, HleCall& call, std::uint32_t address,
                        unsigned width, unsigned height, unsigned format, unsigned type,
                        const PixelStore& store, std::vector<std::byte>* packed, bool* failed) {
    *failed = false;
    if (address == 0 || width == 0 || height == 0) {
        return nullptr;
    }
    const std::size_t pixel = PixelSize(format, type);
    if (pixel == 0) {
        // Unknown layout: fall back to the first mapped byte so the driver at
        // least reads a host address and not a guest one.
        return call.Mapped(address, 1);
    }
    const std::size_t length = ImageSize(width, height, format, type, store.alignment,
                                         store.row_length, store.skip_rows, store.skip_pixels);
    if (length == 0) {
        return call.Mapped(address, 1);
    }
    // Mapped answers with the *host* address of the guest range. Handing the
    // guest address itself to the driver is what faulted inside memmove: the
    // container does not map guest memory where the process can reach it.
    if (std::byte* mapped = call.Mapped(address, length)) {
        return mapped;
    }
    if (length > kMaxStagedBytes) {
        *failed = true;
        return nullptr;
    }
    const std::size_t row_bytes = static_cast<std::size_t>(width) * pixel;
    std::size_t stride =
        static_cast<std::size_t>(store.row_length > 0 ? store.row_length : static_cast<int>(width)) *
        pixel;
    const std::size_t align = static_cast<std::size_t>(store.alignment > 0 ? store.alignment : 1);
    stride = (stride + align - 1) / align * align;
    const std::size_t first =
        static_cast<std::size_t>(store.skip_rows > 0 ? store.skip_rows : 0) * stride +
        static_cast<std::size_t>(store.skip_pixels > 0 ? store.skip_pixels : 0) * pixel;
    packed->assign(static_cast<std::size_t>(height) * row_bytes, std::byte{0});
    for (unsigned y = 0; y < height; ++y) {
        const std::uint32_t source = address + static_cast<std::uint32_t>(first + y * stride);
        std::byte* destination = packed->data() + static_cast<std::size_t>(y) * row_bytes;
        for (std::size_t offset = 0; offset < row_bytes;) {
            const std::size_t to_page = 4096 - ((source + offset) & 4095u);
            const std::size_t chunk = to_page < row_bytes - offset ? to_page : row_bytes - offset;
            if (std::byte* mapped =
                    call.Mapped(static_cast<std::uint32_t>(source + offset), chunk)) {
                std::memcpy(destination + offset, mapped, chunk);
            }
            offset += chunk;
        }
    }
    (void)registry;
    return packed->data();
}

// The same packed copy for a 3D image (or a 2D array texture, which is a 3D
// image with height one). Kept next to the 2D version so the two apply the
// guest's skip, row length and image height exactly once, in the same way.
const void* ImagePixels3D(HleCall& call, std::uint32_t address, unsigned width, unsigned height,
                          unsigned depth, unsigned format, unsigned type, const PixelStore& store,
                          std::vector<std::byte>* packed, bool* failed) {
    *failed = false;
    if (address == 0 || width == 0 || height == 0 || depth == 0) {
        return nullptr;
    }
    const std::size_t pixel = PixelSize(format, type);
    if (pixel == 0) {
        return call.Mapped(address, 1);
    }
    const std::size_t length =
        ImageSize3D(width, height, depth, format, type, store.alignment, store.row_length,
                    store.skip_rows, store.skip_pixels, store.image_height, store.skip_images);
    if (length == 0) {
        return call.Mapped(address, 1);
    }
    if (std::byte* mapped = call.Mapped(address, length)) {
        return mapped;
    }
    if (length > kMaxStagedBytes) {
        *failed = true;
        return nullptr;
    }
    const std::size_t row_bytes = static_cast<std::size_t>(width) * pixel;
    std::size_t stride =
        static_cast<std::size_t>(store.row_length > 0 ? store.row_length : static_cast<int>(width)) *
        pixel;
    const std::size_t align = static_cast<std::size_t>(store.alignment > 0 ? store.alignment : 1);
    stride = (stride + align - 1) / align * align;
    const std::size_t rows =
        static_cast<std::size_t>(store.image_height > 0 ? store.image_height
                                                        : static_cast<int>(height));
    const std::size_t slice = rows * stride;
    const std::size_t first =
        static_cast<std::size_t>(store.skip_images > 0 ? store.skip_images : 0) * slice +
        static_cast<std::size_t>(store.skip_rows > 0 ? store.skip_rows : 0) * stride +
        static_cast<std::size_t>(store.skip_pixels > 0 ? store.skip_pixels : 0) * pixel;
    packed->assign(static_cast<std::size_t>(depth) * static_cast<std::size_t>(height) * row_bytes,
                   std::byte{0});
    for (unsigned z = 0; z < depth; ++z) {
        for (unsigned y = 0; y < height; ++y) {
            const std::uint32_t source = address + static_cast<std::uint32_t>(
                                                      first + z * slice +
                                                      static_cast<std::size_t>(y) * stride);
            std::byte* destination =
                packed->data() +
                (static_cast<std::size_t>(z) * height + y) * row_bytes;
            for (std::size_t offset = 0; offset < row_bytes;) {
                const std::size_t to_page = 4096 - ((source + offset) & 4095u);
                const std::size_t chunk =
                    to_page < row_bytes - offset ? to_page : row_bytes - offset;
                if (std::byte* mapped =
                        call.Mapped(static_cast<std::uint32_t>(source + offset), chunk)) {
                    std::memcpy(destination + offset, mapped, chunk);
                }
                offset += chunk;
            }
        }
    }
    return packed->data();
}

// Bytes a guest image occupies at its own pixel layout, ignoring the guest's
// padding: exactly what the driver reads once the image has been packed.
std::size_t ImageBytes(unsigned width, unsigned height, unsigned depth, unsigned format,
                       unsigned type) {
    const std::size_t pixel = PixelSize(format, type);
    if (pixel == 0) {
        return 0;
    }
    return pixel * static_cast<std::size_t>(width) * static_cast<std::size_t>(height) *
           static_cast<std::size_t>(depth == 0 ? 1 : depth);
}

// The stage a fragmented guest image is packed into. One per thread and reused,
// for the same reason ThreadStagingPool exists: a fragmented atlas upload used to
// allocate the whole image, fault its pages in and free it again right before the
// driver read it. The stage lives only inside the upload that asked for it, so one
// buffer per thread is enough.
std::vector<std::byte>& ImageStaging() {
    static thread_local std::vector<std::byte> staging;
    staging.clear();
    return staging;
}

// Splits a texture upload's cost in two: what the container did before the driver
// saw the pixels (staging a fragmented guest range page by page, juggling the
// unpack state) and what the driver's own upload cost. Only the first half can be
// removed from here, so a number that does not split them cannot say whether there
// is anything to fix.
class UploadCost {
public:
    UploadCost()
        : timing_(armbat::stats::stall_timing.load(std::memory_order_relaxed)),
          enter_(timing_ ? Clock::now() : Clock::time_point()) {}

    // Called immediately before the driver's call, with the bytes it will read.
    void Driver(std::size_t bytes) {
        if (!timing_) {
            return;
        }
        bytes_ = bytes;
        driver_start_ = Clock::now();
        marked_ = true;
    }

    ~UploadCost() {
        if (!timing_) {
            return;
        }
        const auto end = Clock::now();
        const auto before_driver = marked_ ? driver_start_ : end;
        armbat::stats::thread_texture_container_ns += static_cast<std::uint64_t>(
            std::chrono::duration_cast<std::chrono::nanoseconds>(before_driver - enter_).count());
        if (marked_) {
            armbat::stats::thread_texture_driver_ns += static_cast<std::uint64_t>(
                std::chrono::duration_cast<std::chrono::nanoseconds>(end - driver_start_).count());
        }
        armbat::stats::thread_texture_calls += 1;
        armbat::stats::thread_texture_bytes += bytes_;
    }

    UploadCost(const UploadCost&) = delete;
    UploadCost& operator=(const UploadCost&) = delete;

private:
    using Clock = std::chrono::steady_clock;
    bool timing_ = false;
    Clock::time_point enter_;
    Clock::time_point driver_start_;
    bool marked_ = false;
    std::size_t bytes_ = 0;
};

// A staging block owned by the calling thread.
//
// An upload stages the guest's pixels once per mip level, and the arena block
// behind each one costs a mutex and a page walk in front of a copy that is
// already megabytes wide. The block only lives inside the call that asks for it,
// so one buffer per thread is enough. A nested request (a handler that stages a
// second range while the first is still alive) finds the buffer checked out and
// is told to use the arena instead: overwriting the outer copy would corrupt it.
class ThreadStagingPool {
public:
    std::byte* Acquire(std::size_t length) {
        if (busy_) {
            return nullptr;
        }
        if (buffer_.size() < length) {
            try {
                buffer_.resize(length);
            } catch (const std::bad_alloc&) {
                return nullptr;
            }
        }
        busy_ = true;
        return buffer_.data();
    }

    void Release() { busy_ = false; }

private:
    std::vector<std::byte> buffer_;
    bool busy_ = false;
};

ThreadStagingPool& Staging() {
    static thread_local ThreadStagingPool pool;
    return pool;
}

class StagedRead {
public:
    StagedRead(HleRegistry& registry, HleCall& call, std::uint32_t address, std::size_t length)
        : registry_(registry) {
        if (length == 0) {
            ok_ = true;
            return;
        }
        // A null pixels argument is legal on the upload paths: allocate the
        // storage without data. Staging a zero-filled block for it would copy
        // megabytes for every mip level of a texture that has none.
        if (address == 0) {
            ok_ = true;
            return;
        }
        if (static_cast<std::uint64_t>(address) + length > 0xffffffffull) {
            return;
        }
        if (std::byte* mapped = call.Mapped(address, length)) {
            bytes_ = mapped;
            ok_ = true;
            return;
        }
        if (length > kMaxStagedBytes) {
            return;
        }
        std::byte* staging = Staging().Acquire(length);
        if (staging != nullptr) {
            pooled_ = true;
        } else {
            cell_ = registry_.AllocateData(static_cast<std::uint32_t>(length));
            if (cell_ == 0) {
                return;
            }
            staging = static_cast<std::byte*>(registry_.Arena().Ptr(cell_));
            if (staging == nullptr) {
                registry_.ReleaseData(cell_);
                cell_ = 0;
                return;
            }
        }
        std::memset(staging, 0, length);
        // Copy what is mapped one page at a time: the range also straddles the
        // end of a mapping, and the pages before it still hold the pixels.
        for (std::size_t offset = 0; offset < length;) {
            const std::size_t to_page = 4096 - ((address + offset) & 4095u);
            const std::size_t chunk = to_page < length - offset ? to_page : length - offset;
            if (std::byte* source =
                    call.Mapped(static_cast<std::uint32_t>(address + offset), chunk)) {
                std::memcpy(staging + offset, source, chunk);
            }
            offset += chunk;
        }
        bytes_ = staging;
        ok_ = true;
    }

    ~StagedRead() {
        if (pooled_) {
            Staging().Release();
        }
        if (cell_ != 0) {
            registry_.ReleaseData(cell_);
        }
    }

    StagedRead(const StagedRead&) = delete;
    StagedRead& operator=(const StagedRead&) = delete;

    std::byte* bytes() const { return bytes_; }
    bool ok() const { return ok_; }

private:
    HleRegistry& registry_;
    std::uint32_t cell_ = 0;
    std::byte* bytes_ = nullptr;
    bool ok_ = false;
    bool pooled_ = false;
};

// Largest index value in an element buffer, for every index width. A draw that
// reads a client-side vertex array with an element buffer bound has no other way
// to know how far that array is read: the driver resolves the indices itself.
GlesState::IndexMax ScanIndexMax(const std::byte* data, std::size_t length) {
    GlesState::IndexMax out;
    if (data == nullptr) {
        return out;
    }
    for (std::size_t i = 0; i < length; ++i) {
        const auto value = static_cast<std::uint32_t>(data[i]);
        if (value > out.bytes) {
            out.bytes = value;
        }
    }
    for (std::size_t i = 0; i + 1 < length; i += 2) {
        std::uint16_t value = 0;
        std::memcpy(&value, data + i, sizeof(value));
        if (value > out.shorts) {
            out.shorts = value;
        }
    }
    for (std::size_t i = 0; i + 3 < length; i += 4) {
        std::uint32_t value = 0;
        std::memcpy(&value, data + i, sizeof(value));
        if (value > out.words) {
            out.words = value;
        }
    }
    return out;
}

// Keeps the element-buffer index bounds current. A draw that reads client-side
// vertex arrays needs the largest index the buffer can hold; reading it back from
// the driver at draw time would stall the pipeline, so the bound is taken when
// the buffer is uploaded.
void UpdateIndexMax(const std::shared_ptr<GlesState>& state, unsigned int target,
                    std::size_t length, bool replace, const std::byte* data) {
    if (target != 0x8893) {  // GL_ELEMENT_ARRAY_BUFFER
        return;
    }
    std::uint32_t name = 0;
    {
        const std::lock_guard lock(state->mutex);
        name = state->element_buffer;
    }
    if (name == 0) {
        return;
    }
    const GlesState::IndexMax scan = ScanIndexMax(data, length);
    const std::lock_guard lock(state->mutex);
    GlesState::IndexMax& cell = state->index_max[name];
    if (replace) {
        cell = scan;
        return;
    }
    // A partial update can only raise the bound: an over-estimate keeps the check
    // valid, an under-estimate would let a bad index through unread.
    if (scan.bytes > cell.bytes) cell.bytes = scan.bytes;
    if (scan.shorts > cell.shorts) cell.shorts = scan.shorts;
    if (scan.words > cell.words) cell.words = scan.words;
}

// Bytes one vertex array element occupies in guest memory.
std::size_t AttributeElementSize(unsigned int type) {
    switch (type) {
        case 0x1400:  // GL_BYTE
        case 0x1401:  // GL_UNSIGNED_BYTE
            return 1;
        case 0x1402:  // GL_SHORT
        case 0x1403:  // GL_UNSIGNED_SHORT
        case 0x140b:  // GL_HALF_FLOAT
            return 2;
        case 0x1404:  // GL_INT
        case 0x1405:  // GL_UNSIGNED_INT
        case 0x1406:  // GL_FLOAT
        case 0x8368:  // GL_UNSIGNED_INT_2_10_10_10_REV
        case 0x8d9f:  // GL_INT_2_10_10_10_REV
            return 4;
        default:
            return 0;
    }
}

// Recomputes the client-array count. Callers hold state.mutex; the release
// store pairs with the acquire load below, so a draw that sees a non-zero
// count also sees the array fields that made it non-zero.
void RecountClientArrays(GlesState& state) {
    unsigned count = 0;
    for (const GlesState::ClientArray& array : state.attribs) {
        if (array.enabled && array.buffer == 0) {
            ++count;
        }
    }
    // The legacy arrays are checked for enabled alone; ValidateDrawArrays
    // already skips a buffered one. Keep the same answer here.
    count += state.legacy_vertex.enabled ? 1u : 0u;
    count += state.legacy_color.enabled ? 1u : 0u;
    count += state.legacy_normal.enabled ? 1u : 0u;
    count += state.legacy_texcoord.enabled ? 1u : 0u;
    state.client_arrays.store(count, std::memory_order_release);
}

bool HasClientArrays(const std::shared_ptr<GlesState>& state) {
    return state->client_arrays.load(std::memory_order_acquire) != 0;
}

// The driver dereferences a client-side array only when the draw runs, so the
// check belongs here, with the largest vertex index the draw can reach. Only
// arrays without a buffer object need it: with a buffer bound the driver reads
// its own memory.
// The array buffer the guest's vertex attributes read from.
//
// The bind table here sees the calls the guest made, but binding a buffer
// inside a vertex array object reaches the driver directly: the table then
// answers zero while an array buffer is bound. The difference decides what the
// last argument of glVertexAttribPointer means -- a guest address to map, or an
// offset the driver adds itself. Handing the driver a host pointer in the second
// case makes every vertex of every draw come from the wrong place, which is a
// frame with nothing in it. The driver holds the real answer; ask it.
std::uint32_t CurrentArrayBuffer(std::uint32_t tracked) {
    if (tracked != 0) {
        return tracked;
    }
    static const auto get_integer = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
    if (get_integer == nullptr) {
        return 0;
    }
    int binding = 0;
    get_integer(0x8894 /* GL_ARRAY_BUFFER_BINDING */, &binding);
    return static_cast<std::uint32_t>(binding);
}

bool ValidateDrawArrays(HleCall& call, const std::shared_ptr<GlesState>& state,
                        const char* name, std::uint64_t max_index, bool bounded) {
    if (!bounded) {
        return true;
    }
    // An enabled attribute whose array is not in the guest's mapped memory is
    // not a reason to drop the draw. Engines enable an attribute and leave it
    // pointing at nothing when the shader does not read it: a driver that never
    // touches the array renders the frame, while refusing the draw loses every
    // pixel of it -- which is the whole screen when the engine does this for the
    // interface. Turn the attribute off instead, so the draw runs with the
    // constant value the driver would have used without an array behind it.
    // The buffer an attribute reads from is per-vertex-array-object state inside
    // the driver, so a bind that happened inside a VAO leaves the record here
    // saying zero while the attribute is in fact buffered. Taking that record at
    // face value turns a buffer offset into a guest address; when that address is
    // not mapped the attribute was switched off, and an engine that packs its
    // glyph quads this way lost its text: the whole quad sampled one texel.
    static const auto attrib_iv =
        Gl<void (*)(unsigned, int, int*)>("glGetVertexAttribiv");
    {
        const std::lock_guard lock(state->mutex);
        bool repaired = false;
        for (std::size_t i = 0; i < state->attribs.size(); ++i) {
            const GlesState::ClientArray& array = state->attribs[i];
            if (!array.enabled || array.buffer != 0 || array.size <= 0) {
                continue;
            }
            const std::size_t element = AttributeElementSize(array.type);
            if (element == 0) {
                continue;
            }
            // Only the first element is required here, the way a driver reads a
            // client array: it touches what the indices ask for, and a range
            // computed from the largest index of the element buffer reaches past
            // the end of the guest's allocation often enough to switch off an
            // attribute that was perfectly good. That check is what left every
            // glyph of Minecraft's interface sampling one texel -- plain
            // rectangles for text -- while the rest of the frame was fine.
            const std::size_t first =
                static_cast<std::size_t>(array.size) * element;
            if (array.pointer != 0 && call.Mapped(array.pointer, first) != nullptr) {
                continue;
            }
            int binding = 0;
            if (attrib_iv != nullptr) {
                attrib_iv(static_cast<unsigned int>(i), 0x889F /* BUFFER_BINDING */, &binding);
            }
            if (binding != 0) {
                // Buffered after all: the pointer is an offset inside that buffer,
                // not a guest address. Keeping the answer leaves the fast path
                // free of driver queries from here on.
                state->attribs[i].buffer = static_cast<std::uint32_t>(binding);
                repaired = true;
                continue;
            }
            // Not refused and not switched off: the draw reads the array on the
            // GPU, through the container's own mapping, and a driver that cannot
            // see a texel still draws the triangle. Turning the attribute off
            // instead replaced every glyph quad with the value of one texel, and
            // the interface lost its text while the rest of the frame was fine.
        }
        if (repaired) {
            RecountClientArrays(*state);
        }
    }
    // The fixed-function arrays of GLES 1.x are read through the same pointer,
    // and there is no constant value to fall back on there, so those stay
    // refused when their range is missing.
    const auto check = [&](const GlesState::ClientArray& array) {
        if (!array.enabled || array.buffer != 0 || array.size <= 0) {
            return true;
        }
        const std::size_t element = AttributeElementSize(array.type);
        if (element == 0) {
            return true;
        }
        const std::uint64_t stride =
            array.stride > 0 ? static_cast<std::uint64_t>(array.stride)
                             : static_cast<std::uint64_t>(array.size) * element;
        const std::uint64_t end = static_cast<std::uint64_t>(array.pointer) +
                                  max_index * stride +
                                  static_cast<std::uint64_t>(array.size) * element;
        if (end > 0xffffffffull) {
            RejectBuffer(name, array.pointer, 1);
            return false;
        }
        const std::size_t length = static_cast<std::size_t>(end - array.pointer);
        if (call.Mapped(array.pointer, length) == nullptr) {
            RejectBuffer(name, array.pointer, length);
            return false;
        }
        return true;
    };
    const std::lock_guard lock(state->mutex);
    return check(state->legacy_vertex) && check(state->legacy_color) &&
           check(state->legacy_normal) && check(state->legacy_texcoord);
}

// Largest index in a guest-side index array, or false when the array cannot be
// read. Only the legacy path (no element buffer) reaches this.
bool ScanClientIndices(HleCall& call, std::uint32_t address, int count, unsigned int type,
                       std::uint64_t* max_index) {
    const std::size_t element = IndexSize(type);
    if (element == 0 || count <= 0) {
        return false;
    }
    const std::size_t length = static_cast<std::size_t>(count) * element;
    const std::byte* indices = call.Mapped(address, length);
    if (indices == nullptr) {
        return false;
    }
    std::uint64_t largest = 0;
    for (int i = 0; i < count; ++i) {
        std::uint32_t value = 0;
        if (element == 1) {
            value = static_cast<unsigned char>(indices[i]);
        } else if (element == 2) {
            std::uint16_t half = 0;
            std::memcpy(&half, indices + static_cast<std::size_t>(i) * 2, sizeof(half));
            value = half;
        } else {
            std::memcpy(&value, indices + static_cast<std::size_t>(i) * 4, sizeof(value));
        }
        if (value > largest) {
            largest = value;
        }
    }
    *max_index = largest;
    return true;
}

// The buffer the container believes is bound to target, in the terms the guest
// uses. Never called while the state mutex is already held elsewhere in a way
// that matters: every caller takes the lock around it.
std::uint32_t TrackedBinding(const GlesState& state, unsigned int target) {
    const auto found = state.bindings.find(target);
    if (found != state.bindings.end()) {
        return found->second;
    }
    switch (target) {
        case 0x8892:  // GL_ARRAY_BUFFER
            return state.array_buffer;
        case 0x8893:  // GL_ELEMENT_ARRAY_BUFFER
            return state.element_buffer;
        case 0x88ec:  // GL_PIXEL_UNPACK_BUFFER
            return state.unpack_buffer;
        case 0x88eb:  // GL_PIXEL_PACK_BUFFER
            return state.pack_buffer;
        default:
            return 0;
    }
}

// Records what the driver has bound to target. The caller holds the state mutex.
void SetTrackedBinding(GlesState& state, unsigned int target, std::uint32_t buffer) {
    state.bindings[target] = buffer;
    switch (target) {
        case 0x8892:  // GL_ARRAY_BUFFER
            state.array_buffer = buffer;
            break;
        case 0x8893:  // GL_ELEMENT_ARRAY_BUFFER
            state.element_buffer = buffer;
            break;
        case 0x88ec:  // GL_PIXEL_UNPACK_BUFFER
            state.unpack_buffer = buffer;
            break;
        case 0x88eb:  // GL_PIXEL_PACK_BUFFER
            state.pack_buffer = buffer;
            break;
        default:
            break;
    }
}

// The query that reads back a glBindBuffer target, for every buffer target of
// ES 3.2 (table 6.1). 0 for anything else, which the driver refuses.
unsigned int BufferBindingQuery(unsigned int target) {
    switch (target) {
        case 0x8892: return 0x8894;  // GL_ARRAY_BUFFER
        case 0x8893: return 0x8895;  // GL_ELEMENT_ARRAY_BUFFER
        case 0x88eb: return 0x88ed;  // GL_PIXEL_PACK_BUFFER
        case 0x88ec: return 0x88ef;  // GL_PIXEL_UNPACK_BUFFER
        case 0x8f36: return 0x8f36;  // GL_COPY_READ_BUFFER, same value as its binding
        case 0x8f37: return 0x8f37;  // GL_COPY_WRITE_BUFFER, same value as its binding
        case 0x8c8e: return 0x8c8f;  // GL_TRANSFORM_FEEDBACK_BUFFER
        case 0x8a11: return 0x8a28;  // GL_UNIFORM_BUFFER
        case 0x92c0: return 0x92c1;  // GL_ATOMIC_COUNTER_BUFFER
        case 0x90ee: return 0x90ef;  // GL_DISPATCH_INDIRECT_BUFFER
        case 0x8f3f: return 0x8f43;  // GL_DRAW_INDIRECT_BUFFER
        case 0x90d2: return 0x90d3;  // GL_SHADER_STORAGE_BUFFER
        case 0x8c2a: return 0x8c2a;  // GL_TEXTURE_BUFFER, same value as its binding
        default: return 0;
    }
}

// The mapping the guest means by glUnmapBuffer(target) or
// glFlushMappedBufferRange(target): the range on the buffer bound to that target
// and, when the engine unmapped without rebinding, the only range still open on
// the target. The caller holds the state mutex.
bool FindMapping(GlesState& state, unsigned int target, GlesState::Mapping* mapping,
                 unsigned int* owner) {
    const std::uint32_t buffer = TrackedBinding(state, target);
    const auto found = state.mappings.find(buffer);
    if (found != state.mappings.end()) {
        *mapping = found->second;
        *owner = found->first;
        return true;
    }
    for (const auto& entry : state.mappings) {
        if (entry.second.target == target) {
            *mapping = entry.second;
            *owner = entry.first;
            return true;
        }
    }
    return false;
}

// Reads a range of the buffer bound to target. glGetBufferSubData is not on
// every driver (this one does not export it), and mapping the same range is the
// portable way to get the bytes out; without it a guest that maps a range for
// reading gets zeros back and works on data it never wrote.
bool ReadBackRange(unsigned int target, std::intptr_t offset, std::intptr_t length, void* out) {
    const auto read_back =
        Gl<void (*)(unsigned int, std::intptr_t, std::intptr_t, void*)>("glGetBufferSubData");
    if (read_back != nullptr) {
        read_back(target, offset, length, out);
    } else {
        const auto map = Gl<void* (*)(unsigned int, std::intptr_t, std::intptr_t, unsigned int)>(
            "glMapBufferRange");
        const auto unmap = Gl<unsigned char (*)(unsigned int)>("glUnmapBuffer");
        if (map == nullptr || unmap == nullptr) {
            return false;
        }
        const auto* source =
            static_cast<const unsigned char*>(map(target, offset, length, 0x0001u /* READ */));
        if (source == nullptr) {
            return false;
        }
        std::memcpy(out, source, static_cast<std::size_t>(length));
        unmap(target);
    }
    // The read is the container's own call: an error it raises must not be left
    // for the guest to read as the answer to its next query.
    const auto take_error = Gl<unsigned int (*)(void)>("glGetError");
    if (take_error != nullptr) {
        take_error();
    }
    return true;
}

// The staging cell of a mapped range reaches the driver through glBufferSubData,
// which writes into the buffer bound to the target at that moment. The engine may
// have rebound the target since it mapped, so the binding is set to the mapped
// buffer for the duration of the upload and put back afterwards.
void UploadMappedRange(HleRegistry& registry, GlesState& state, unsigned int target,
                       const GlesState::Mapping& mapping, std::intptr_t offset,
                       std::intptr_t length) {
    if (!mapping.writable || mapping.cell == 0 || length <= 0 || offset < 0) {
        return;
    }
    if (offset >= mapping.length) {
        return;
    }
    if (offset + length > mapping.length) {
        length = mapping.length - offset;
    }
    const auto upload =
        Gl<void (*)(unsigned int, std::intptr_t, std::intptr_t, const void*)>("glBufferSubData");
    if (upload == nullptr) {
        return;
    }
    const auto* bytes = static_cast<const std::byte*>(registry.Arena().Ptr(mapping.cell));
    if (bytes == nullptr) {
        return;
    }
    std::uint32_t current = 0;
    {
        const std::lock_guard lock(state.mutex);
        current = TrackedBinding(state, target);
    }
    const auto bind = Gl<void (*)(unsigned int, unsigned int)>("glBindBuffer");
    const bool rebind = bind != nullptr && mapping.buffer != 0 && current != mapping.buffer;
    if (rebind) {
        bind(target, mapping.buffer);
    }
    upload(target, mapping.offset + offset, length, bytes + offset);
    if (rebind) {
        bind(target, current);
    }
}

// The pixels argument of an upload call in the form the driver takes it. A bound
// GL_PIXEL_UNPACK_BUFFER makes the argument an offset into that buffer, so no
// guest memory is involved; otherwise the guest range is checked and, when it is
// not entirely mapped, served from a staging copy instead of being dropped.
class UploadPixels {
public:
    UploadPixels(HleRegistry& registry, HleCall& call,
                 const std::shared_ptr<GlesState>& state, std::uint32_t address,
                 std::size_t length, const char* name) {
        std::uint32_t unpack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            unpack_buffer = state->unpack_buffer;
        }
        if (unpack_buffer != 0) {
            bytes_ = BufferOffsetValue(address);
            ok_ = true;
            return;
        }
        staged_ = std::make_unique<StagedRead>(registry, call, address, length);
        if (!staged_->ok()) {
            RejectBuffer(name, address, length);
            return;
        }
        bytes_ = staged_->bytes();
        ok_ = true;
    }

    void* bytes() const { return bytes_; }
    bool ok() const { return ok_; }
    // False when a pixel unpack buffer was bound: the address is then an offset
    // inside the buffer object, not a pointer into guest memory, and only GL may
    // read it. Code that needs the bytes on the CPU has to refuse such a call.
    bool cpu() const { return staged_ != nullptr; }

private:
    std::unique_ptr<StagedRead> staged_;
    void* bytes_ = nullptr;
    bool ok_ = false;
};

// A texture this container decoded is one tightly packed array of RGBA rows.
// A plain glTexImage2D/glTexSubImage2D does not read it that way: it honours
// whatever unpack state the guest left behind -- alignment, row length, the
// skip values, and on ES 3 the pixel unpack buffer -- none of which applied to
// the compressed call that produced these pixels. Each parameter the guest
// actually changed is reset for the upload and put back afterwards; the ones it
// never touched are never sent to the driver, so an ES 2 context is not handed
// a name it would reject.
class TightUnpack {
public:
    explicit TightUnpack(const std::shared_ptr<GlesState>& state) {
        // The store is owned by GlesState and is written by glPixelStorei and
        // glBindBuffer from whichever thread the guest runs them on: read it
        // under the same lock those handlers take, once, and work from the
        // snapshot. UnpackStoreLocked() expects that lock to be held.
        {
            const std::lock_guard lock(state->mutex);
            saved_ = UnpackStoreLocked(*state);
            buffer_ = state->unpack_buffer;
        }
        // The same library question as the upload below: on a GLES 1.x context
        // the entry points live in libGLESv1_CM, and a driver that does not
        // export them elsewhere would leave the unpack state set -- with
        // GL_UNPACK_ALIGNMENT at 8 an odd-width RGBA row reads wrong.
        const bool legacy = CurrentContextVersion() == 1;
        store_ = legacy ? Gl1<void (*)(unsigned int, int)>("glPixelStorei")
                        : Gl<void (*)(unsigned int, int)>("glPixelStorei");
        bind_ = legacy ? Gl1<void (*)(unsigned int, unsigned int)>("glBindBuffer")
                       : Gl<void (*)(unsigned int, unsigned int)>("glBindBuffer");
        if (store_ == nullptr) {
            return;
        }
        if (saved_.alignment != 1) {
            store_(0x0cf5 /* GL_UNPACK_ALIGNMENT */, 1);
        }
        if (saved_.row_length != 0) {
            store_(0x0cf2 /* GL_UNPACK_ROW_LENGTH */, 0);
        }
        if (saved_.skip_rows != 0) {
            store_(0x0cf3 /* GL_UNPACK_SKIP_ROWS */, 0);
        }
        if (saved_.skip_pixels != 0) {
            store_(0x0cf4 /* GL_UNPACK_SKIP_PIXELS */, 0);
        }
        if (saved_.image_height != 0) {
            store_(0x806e /* GL_UNPACK_IMAGE_HEIGHT */, 0);
        }
        if (saved_.skip_images != 0) {
            store_(0x806d /* GL_UNPACK_SKIP_IMAGES */, 0);
        }
        if (buffer_ != 0 && bind_ != nullptr) {
            bind_(0x88ec /* GL_PIXEL_UNPACK_BUFFER */, 0);
        }
    }
    TightUnpack(const TightUnpack&) = delete;
    TightUnpack& operator=(const TightUnpack&) = delete;
    ~TightUnpack() {
        if (store_ == nullptr) {
            return;
        }
        if (saved_.alignment != 1) {
            store_(0x0cf5, saved_.alignment);
        }
        if (saved_.row_length != 0) {
            store_(0x0cf2, saved_.row_length);
        }
        if (saved_.skip_rows != 0) {
            store_(0x0cf3, saved_.skip_rows);
        }
        if (saved_.skip_pixels != 0) {
            store_(0x0cf4, saved_.skip_pixels);
        }
        if (saved_.image_height != 0) {
            store_(0x806e, saved_.image_height);
        }
        if (saved_.skip_images != 0) {
            store_(0x806d, saved_.skip_images);
        }
        if (buffer_ != 0 && bind_ != nullptr) {
            bind_(0x88ec, buffer_);
        }
    }

private:
    PixelStore saved_;
    std::uint32_t buffer_ = 0;
    void (*store_)(unsigned int, int) = nullptr;
    void (*bind_)(unsigned int, unsigned int) = nullptr;
};

// Copies `text` into a guest cell and returns its address. The cell is reused as
// long as the text does not change: the guest keeps the pointer, so it has to
// stay valid and identical between calls.
std::uint32_t StringCellAddress(HleRegistry& registry, StringCell& cell,
                                const std::string& text) {
    if (cell.address == 0 || cell.text != text) {
        if (cell.address != 0) {
            registry.ReleaseData(cell.address);
        }
        cell.text = text;
        cell.address = registry.AllocateData(static_cast<std::uint32_t>(text.size() + 1));
        if (cell.address == 0) {
            return 0;
        }
        std::memcpy(registry.Arena().Ptr(cell.address), text.c_str(), text.size() + 1);
    }
    return cell.address;
}

// The capability table. `core_version` is the context version whose core API
// already contains the extension's functionality: a driver on that version does
// not have to repeat the old name, and a driver that stopped repeating it is not
// missing the feature. Demanding the driver name for everything is what made
// packed_depth_stencil disappear on an ES 3 context -- and without it an engine
// builds a depth-only renderbuffer, attaches it at the stencil point and keeps
// drawing into an incomplete framebuffer: every draw fails with
// GL_INVALID_FRAMEBUFFER_OPERATION and the window presents pure black while all
// counters look healthy. The tokens are the same numbers in both worlds
// (GL_DEPTH24_STENCIL8_OES == GL_DEPTH24_STENCIL8), so reporting the name is
// enough; nothing else has to change.
//
// 0 in `core_version` means "only when the driver lists it". The list must not
// be empty: engines probe it to pick internal formats for off-screen targets.
//
// `max_version` bounds a name to the API that actually serves it. GL_OES_frame-
// buffer_object is the case that forced the field: its entry points are the
// OES-suffixed ones, and the handlers below reach them through libGLESv1_CM
// only. Announcing it on an ES 2 or 3 context tells the guest that
// glBindFramebufferOES works there, and the guest then picks that call instead
// of the core one. The functionality is core from ES 2 on, so nothing is lost.
struct SafeExtension {
    const char* name;
    int core_version;
    int max_version;  // 0 = no upper bound
};

constexpr SafeExtension kSafeExtensions[] = {
    {"GL_OES_framebuffer_object", 0, 1},
    {"GL_OES_packed_depth_stencil", 3, 0},
    {"GL_OES_depth24", 3, 0},
    {"GL_OES_rgb8_rgba8", 3, 0},
    {"GL_OES_fbo_render_mipmap", 3, 0},
    {"GL_OES_standard_derivatives", 3, 0},
    {"GL_OES_stencil8", 3, 0},
    {"GL_OES_stencil4", 0, 0},
    {"GL_EXT_texture_format_BGRA8888", 0, 0},
    // Compressed formats are advertised only when the driver lists them, with
    // one exception: ETC1 is decoded by the container itself (DecodeEtc1), so
    // the claim holds on any GPU. Hiding the compressed names made an engine
    // that picks its page by capability skip every compressed page without a GL
    // call and without an error.
    {"GL_OES_compressed_ETC1_RGB8_texture", 0, 0},
    {"GL_IMG_texture_compression_pvrtc", 0, 0},
    {"GL_AMD_compressed_ATC_texture", 0, 0},
    {"GL_EXT_texture_compression_dxt1", 0, 0},
    {"GL_EXT_texture_compression_s3tc", 0, 0},
};

// ETC1 (GL_ETC1_RGB8_OES). The container decodes it instead of forwarding it,
// which is what makes the advertised name true on a driver that has no ETC1 of
// its own: old games ship ETC1 pages and a newer GPU need not accept them.
constexpr unsigned kEtc1Rgb8Oes = 0x8d64;

// Four modifiers per table: the two index bits are magnitude and sign, so each
// table holds +small, +large, -small, -large. A two-value table was both short
// by half and had no negative arm at all, which turned every block into a
// brightened copy of its base color.
constexpr int kEtc1Modifiers[8][4] = {
    {2, 8, -2, -8},       {5, 17, -5, -17},     {9, 29, -9, -29},
    {13, 42, -13, -42},   {18, 60, -18, -60},   {24, 80, -24, -80},
    {33, 106, -33, -106}, {47, 183, -47, -183},
};

// One ETC1 page decodes into RGBA, four bytes per pixel, so the size the guest
// may ask for is bounded by memory, not by taste: 4096x4096 is already 64 MiB.
// Past this the page is refused and reported, never dropped silently.
constexpr std::size_t kEtc1MaxBytes = 64u << 20;

// The largest side the decoder accepts: the driver's own GL_MAX_TEXTURE_SIZE,
// bounded by the allocation budget above. Querying it keeps the answer
// consistent with what the guest was told about the device, instead of a
// constant that quietly disagrees with the advertised limit. 4096 when the
// driver cannot say, which every GPU this container runs on exceeds.
int Etc1MaxDimension() {
    // Per context, like the extension list: two contexts of different versions
    // can report different GL_MAX_TEXTURE_SIZE, and a limit computed once per
    // process would hand the second one the first one's answer.
    const int version = CurrentContextVersion();
    void* const context = CurrentEglContext();
    static std::mutex cache_mutex;
    static void* cached_context = nullptr;
    static int cached_version = -1;
    static int cached_limit = 0;
    const std::lock_guard lock(cache_mutex);
    if (context != nullptr && context == cached_context && version == cached_version) {
        return cached_limit;
    }
    int max = 4096;
    const auto get_integer = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
    int reported = 0;
    if (get_integer != nullptr) {
        get_integer(0x0d33 /* GL_MAX_TEXTURE_SIZE */, &reported);
    }
    if (reported >= 64) {
        max = reported;
    }
    while (max > 64 && static_cast<std::size_t>(max) * static_cast<std::size_t>(max) * 4u >
                           kEtc1MaxBytes) {
        max /= 2;
    }
    if (context != nullptr) {
        cached_context = context;
        cached_version = version;
        cached_limit = max;
    }
    return max;
}

int ClampByte(int value) {
    return value < 0 ? 0 : (value > 255 ? 255 : value);
}

// Differential channels are 5 bits wide; the top three are replicated into the
// low ones so that the full scale reaches 255, the same way a 4-bit channel is
// scaled by 17.
int ExpandEtc1FiveBit(int value) {
    return (value << 3) | (value >> 2);
}

// One 64-bit ETC1 block into a 4x4 RGBA8888 tile of 64 bytes. From the most
// significant byte the layout is: the three color pairs, then the two table
// codewords with the differential and flip flags, then the 32-bit index map.
// The index of a pixel is bit x*4+y of the low 16-bit plane (index bit 0) and of
// the plane at +16 (index bit 1) -- column-major, not row-major.
void DecodeEtc1Block(std::uint64_t block, unsigned char* out) {
    const bool differential = ((block >> 33) & 1u) != 0;
    const bool flip = ((block >> 32) & 1u) != 0;
    const int table1 = static_cast<int>((block >> 37) & 7u);
    const int table2 = static_cast<int>((block >> 34) & 7u);
    int palette1[3];
    int palette2[3];
    if (differential) {
        // Five-bit base plus a signed three-bit delta for the second palette.
        for (int c = 0; c < 3; ++c) {
            const int shift = 59 - c * 8;
            const int base = static_cast<int>((block >> shift) & 0x1fu);
            const int raw = static_cast<int>((block >> (shift - 3)) & 7u);
            const int delta = (raw & 4) != 0 ? raw - 8 : raw;  // sign-extend 3 bits
            const int other = base + delta;
            palette1[c] = ExpandEtc1FiveBit(base);
            palette2[c] = ExpandEtc1FiveBit(other < 0 ? 0 : (other > 31 ? 31 : other));
        }
    } else {
        for (int c = 0; c < 3; ++c) {
            const int shift = 60 - c * 8;
            palette1[c] = static_cast<int>((block >> shift) & 0xfu) * 17;
            palette2[c] = static_cast<int>((block >> (shift - 4)) & 0xfu) * 17;
        }
    }
    const auto* mods1 = kEtc1Modifiers[table1];
    const auto* mods2 = kEtc1Modifiers[table2];
    const std::uint32_t indices = static_cast<std::uint32_t>(block & 0xffffffffu);
    for (int y = 0; y < 4; ++y) {
        for (int x = 0; x < 4; ++x) {
            const int bit = x * 4 + y;
            const unsigned index = ((indices >> (16 + bit)) & 1u) * 2u | ((indices >> bit) & 1u);
            const bool second = flip ? (y >= 2) : (x >= 2);
            const int* base = second ? palette2 : palette1;
            const int modifier = (second ? mods2 : mods1)[index];
            unsigned char* pixel = out + static_cast<std::size_t>(y * 4 + x) * 4;
            pixel[0] = static_cast<unsigned char>(ClampByte(base[0] + modifier));
            pixel[1] = static_cast<unsigned char>(ClampByte(base[1] + modifier));
            pixel[2] = static_cast<unsigned char>(ClampByte(base[2] + modifier));
            pixel[3] = 255;
        }
    }
}

// Decodes a whole ETC1 image into a tightly packed RGBA8888 buffer, `width*4`
// bytes per row. The last block column and row may cover pixels the image does
// not have: those are dropped here rather than left in the buffer, because the
// upload passes `width` and `height` and the driver then reads rows of exactly
// `width*4` bytes -- a block-aligned stride would shear every row.
std::vector<unsigned char> DecodeEtc1(const void* data, std::size_t size, int width, int height) {
    std::vector<unsigned char> out;
    if (data == nullptr || width <= 0 || height <= 0) {
        return out;
    }
    const int limit = Etc1MaxDimension();
    if (width > limit || height > limit) {
        // The guest chose this size from the GL_MAX_TEXTURE_SIZE it was given,
        // so a refusal here is the container's limit, not a broken request. Say
        // so once: the texture is lost either way, and a lost texture with no
        // line explaining it is what took days to find the last time.
        static std::atomic<bool> reported{false};
        if (!reported.exchange(true)) {
            ARMBAT_LOG_WARN("Armbat",
                            "gles: ETC1 %dx%d refused, this container decodes up to %d",
                            width, height, limit);
        }
        return out;
    }
    const int blocks_x = (width + 3) / 4;
    const int blocks_y = (height + 3) / 4;
    const std::size_t blocks = static_cast<std::size_t>(blocks_x) * static_cast<std::size_t>(blocks_y);
    if (size < blocks * 8) {  // the guest buffer must hold every block we read
        return out;
    }
    out.assign(static_cast<std::size_t>(width) * static_cast<std::size_t>(height) * 4, 255);
    const auto* bytes = static_cast<const unsigned char*>(data);
    unsigned char tile[64];
    for (int by = 0; by < blocks_y; ++by) {
        for (int bx = 0; bx < blocks_x; ++bx) {
            std::uint64_t block = 0;
            const std::size_t at = (static_cast<std::size_t>(by) * blocks_x + bx) * 8;
            for (int i = 0; i < 8; ++i) {
                block = (block << 8) | bytes[at + i];
            }
            DecodeEtc1Block(block, tile);
            const int columns = (bx * 4 + 4 <= width) ? 4 : width - bx * 4;
            for (int y = 0; y < 4; ++y) {
                const int row = by * 4 + y;
                if (row >= height || columns <= 0) {
                    break;
                }
                std::memcpy(out.data() + (static_cast<std::size_t>(row) * width + bx * 4) * 4,
                            tile + y * 16, static_cast<std::size_t>(columns) * 4);
            }
        }
    }
    return out;
}

// The driver's extension list, read the way the current context allows. An ES 3
// context keeps glGetString(GL_EXTENSIONS) valid; glGetStringi is an additional
// indexed way to enumerate the same list, so on ES 3 the indexed path is tried
// first and the single string is the fallback when it yields nothing. Before
// ES 3 that indexed path must not run at all: GL_NUM_EXTENSIONS is not a valid
// glGetIntegerv pname there, the call would fail and leave GL_INVALID_ENUM
// behind, and the guest reads that error as the failure of whatever it checks
// next. A GLES 1.x context answers only through libGLESv1_CM -- its entry points
// are a different library and a different surface -- so the resolver follows the
// context version, the same way the glGetString handler does.
std::vector<std::string> DriverExtensions() {
    std::vector<std::string> out;
    const int version = CurrentContextVersion();
    const bool legacy = version == 1;
    const auto get_string =
        legacy ? Gl1<const unsigned char* (*)(unsigned int)>("glGetString")
               : Gl<const unsigned char* (*)(unsigned int)>("glGetString");
    const auto get_string_i =
        legacy ? nullptr
               : Gl<const unsigned char* (*)(unsigned int, unsigned int)>("glGetStringi");
    const auto get_integer =
        legacy ? nullptr : Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
    if (get_string_i != nullptr && get_integer != nullptr && version >= 3) {
        int count = 0;
        get_integer(0x821d, &count);  // GL_NUM_EXTENSIONS
        if (count > 0 && count < 4096) {
            for (int i = 0; i < count; ++i) {
                const unsigned char* name = get_string_i(0x1f03, i);
                if (name != nullptr) {
                    out.emplace_back(reinterpret_cast<const char*>(name));
                }
            }
        }
    }
    if (out.empty() && get_string != nullptr) {
        const unsigned char* all = get_string(0x1f03);
        if (all != nullptr) {
            const char* text = reinterpret_cast<const char*>(all);
            const std::size_t length = std::strlen(text);
            std::size_t at = 0;
            while (at < length) {
                std::size_t end = at;
                while (end < length && text[end] != ' ') {
                    ++end;
                }
                if (end > at) {
                    out.emplace_back(text + at, end - at);
                }
                at = end + 1;
            }
        }
    }
    return out;
}

// What the container tells the guest it supports: the core capabilities of the
// context version plus the extensions the driver really lists. On an ES 2.0
// context the driver lists extensions in one string; on an ES 3.0 context the
// guest enumerates them through GL_NUM_EXTENSIONS and glGetStringi, and that is
// the path Unity 5.3 takes. Answering zero there made it believe the GPU had no
// packed_depth_stencil -- and no other extension at all -- so it fell back to a
// framebuffer the driver rejects every draw against: black window, healthy
// counters.
//
// Cached per EGL context. The guest asks once per index, and re-reading the
// whole driver list on every index is quadratic traffic in the middle of
// graphics initialisation. A process may hold contexts with different versions,
// so the cache key is the context pointer, not the process.
std::vector<std::string> AdvertisedExtensions() {
    const int version = CurrentContextVersion();
    void* const context = CurrentEglContext();
    static std::mutex cache_mutex;
    static std::vector<std::string> cached;
    static void* cached_context = nullptr;
    static int cached_version = -1;
    {
        const std::lock_guard lock(cache_mutex);
        if (context != nullptr && context == cached_context && version == cached_version &&
            !cached.empty()) {
            return cached;
        }
    }
    const std::vector<std::string> driver = DriverExtensions();
    std::vector<std::string> out;
    const auto listed = [&driver](const char* name) {
        for (const std::string& have : driver) {
            if (have == name) {
                return true;
            }
        }
        return false;
    };
    for (const SafeExtension& entry : kSafeExtensions) {
        if (entry.max_version != 0 && version > entry.max_version) {
            continue;
        }
        const bool core = entry.core_version != 0 && version >= entry.core_version;
        if (!core && !listed(entry.name)) {
            continue;
        }
        out.emplace_back(entry.name);
    }
    // ETC1 is decoded by the container itself, so it does not depend on the
    // driver at all. An engine that cannot see it picks no compressed page and
    // waits for artwork nobody will upload -- silently, with healthy counters.
    bool has_etc1 = false;
    for (const std::string& name : out) {
        if (name == "GL_OES_compressed_ETC1_RGB8_texture") {
            has_etc1 = true;
            break;
        }
    }
    if (!has_etc1) {
        // The extended path serves ETC1 in software on any driver, and the list
        // above always carries the matching format, so the claim is true here.
        // Forced only when the compressed-format list can carry the format too:
        // a guest that cross-checks the two answers must not find the extension
        // without a matching entry, which is the same silent skip again.
        out.emplace_back("GL_OES_compressed_ETC1_RGB8_texture");
    }
    {
        const std::lock_guard lock(cache_mutex);
        cached = out;
        cached_context = context;
        cached_version = version;
    }
    // One line at startup: the guest's whole capability answer, which is what
    // decides whether a compressed page is ever requested. The second line
    // lists what the driver really offers but the allow-list above hides. An
    // engine never complains about a capability it cannot see: it silently
    // takes another path, and the only visible symptom is a screen that waits
    // forever for content that will never be produced. Both lines exist so that
    // a missing name is visible in the first seconds of a log instead of after
    // days of tracing.
    static std::atomic<bool> logged{false};
    if (!logged.exchange(true)) {
        std::string all;
        for (const std::string& name : out) {
            all += name;
            all += ' ';
        }
        ARMBAT_LOG_INFO("Armbat", "gles: advertising %u of %u driver extensions: %s",
                        static_cast<unsigned>(out.size()),
                        static_cast<unsigned>(driver.size()), all.c_str());
        std::string hidden;
        unsigned hidden_count = 0;
        for (const std::string& name : driver) {
            bool advertised = false;
            for (const std::string& shown : out) {
                if (shown == name) {
                    advertised = true;
                    break;
                }
            }
            if (advertised) {
                continue;
            }
            ++hidden_count;
            if (hidden_count <= 48) {
                hidden += name;
                hidden += ' ';
            }
        }
        if (hidden_count != 0) {
            ARMBAT_LOG_INFO("Armbat", "gles: hidden from the guest (%u): %s%s", hidden_count,
                            hidden.c_str(), hidden_count > 48 ? "..." : "");
        }
    }
    return out;
}

// Mechanical handlers, generated by tools/gen_gles.py from the NDK's own GLES
// headers. Included inside the anonymous namespace so Gl<>/FloatArg stay
// private to this file, and so the generated function gets internal linkage.
#include "generated/guest_gles_auto.inc"

// ---- uniform precision across the two stages -------------------------------
//
// GLSL ES 1.00 section 4.3.4: uniforms with the same name must match in type and
// precision across the shaders linked into one program. The drivers of the era
// this container exists for did not enforce it, so an archive can ship a pair
// that disagrees: N.O.V.A. 3 declares `uniform highp float WaveTime` in a vertex
// shader and `lowp` in the fragment one, a current Mali compiler refuses the
// link ("L0001 The fragment floating-point variable WaveTime does not match the
// vertex variable WaveTime"), and the effect it drives never renders.
//
// Only a link the driver refused is touched, so a driver that accepts such a
// pair links it exactly as shipped. Sources are read back from the driver,
// which holds them for as long as the shader exists, including one deleted
// while still attached.

// One `uniform <precision> <type> <name>;` the scanner understood, and where the
// precision word sits so it can be replaced in place.
struct UniformDecl {
    std::string name;
    int rank = 0;
    std::size_t precision_at = 0;
    std::size_t precision_len = 0;
};

// lowp < mediump < highp; 0 means no qualifier, which is left alone: its meaning
// depends on the stage's default precision, and changing one is not a local edit.
int PrecisionRank(std::string_view word) {
    if (word == "lowp") { return 1; }
    if (word == "mediump") { return 2; }
    if (word == "highp") { return 3; }
    return 0;
}

const char* PrecisionName(int rank) {
    return rank == 1 ? "lowp" : rank == 2 ? "mediump" : "highp";
}

bool IdentifierChar(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
}

// The GLSL ES 1.00 whitespace set, section 3.1.
bool SpaceChar(char c) {
    return c == ' ' || c == '\t' || c == '\v' || c == '\f' || c == '\r' || c == '\n';
}

// highp is optional in the fragment language (GLSL ES 1.00 section 4.5.4), and
// a driver without it reports the fragment highp float format as precision 0.
// First read after a failed link, so a context is current.
int FragmentHighestRank() {
    static const int rank = [] {
        const auto query =
            Gl<void (*)(unsigned int, unsigned int, int*, int*)>("glGetShaderPrecisionFormat");
        int range[2] = {};
        int precision = 0;
        if (query != nullptr) {
            query(0x8b30 /* GL_FRAGMENT_SHADER */, 0x8df2 /* GL_HIGH_FLOAT */, range, &precision);
        }
        return precision > 0 ? 3 : 2;
    }();
    return rank;
}

// Declarations with an explicit precision qualifier and a single name.
// Deliberately narrow: a declaration this does not recognise stays as it was.
std::vector<UniformDecl> ScanUniforms(const std::string& source) {
    // Comments are blanked in place, so offsets into `code` address `source`
    // and a commented-out declaration cannot invent a disagreement.
    std::string code = source;
    std::size_t i = 0;
    while (i + 1 < code.size()) {
        std::size_t end = 0;
        if (code[i] == '/' && code[i + 1] == '/') {
            end = std::min(code.find('\n', i), code.size());
        } else if (code[i] == '/' && code[i + 1] == '*') {
            const std::size_t close = code.find("*/", i + 2);
            end = close == std::string::npos ? code.size() : close + 2;
        } else {
            ++i;
            continue;
        }
        for (; i < end; ++i) {
            if (code[i] != '\n') { code[i] = ' '; }
        }
    }

    const auto skip_space = [&code](std::size_t at) {
        while (at < code.size() && SpaceChar(code[at])) { ++at; }
        return at;
    };
    const auto word_at = [&code](std::size_t at) {
        std::size_t end = at;
        while (end < code.size() && IdentifierChar(code[end])) { ++end; }
        return std::string_view(code).substr(at, end - at);
    };
    std::vector<UniformDecl> found;
    std::size_t at = 0;
    while ((at = code.find("uniform", at)) != std::string::npos) {
        const std::size_t keyword = at;
        at += 7;
        if ((keyword > 0 && IdentifierChar(code[keyword - 1])) ||
            (at < code.size() && IdentifierChar(code[at]))) {
            continue;  // part of a longer identifier
        }
        std::size_t next = skip_space(at);
        const std::string_view precision = word_at(next);
        const int rank = PrecisionRank(precision);
        if (rank == 0) {
            continue;
        }
        const std::size_t precision_at = next;
        next = skip_space(next + precision.size());
        const std::string_view type = word_at(next);
        next = skip_space(next + type.size());
        const std::string_view name = word_at(next);
        if (type.empty() || name.empty()) {
            continue;
        }
        // `uniform lowp float a, b;` gives both names one qualifier, so it
        // cannot be rewritten for one of them.
        const std::size_t end = code.find(';', next);
        if (end == std::string::npos || code.find(',', next) < end) {
            continue;
        }
        found.push_back(UniformDecl{std::string(name), rank, precision_at, precision.size()});
    }
    return found;
}

// Gives each named uniform its wanted precision, back to front so the offsets
// the scan took stay valid.
std::string MatchPrecision(std::string source, const std::vector<UniformDecl>& decls,
                           const std::unordered_map<std::string, int>& wanted) {
    for (auto it = decls.rbegin(); it != decls.rend(); ++it) {
        const auto found = wanted.find(it->name);
        if (found != wanted.end() && found->second != it->rank) {
            source.replace(it->precision_at, it->precision_len, PrecisionName(found->second));
        }
    }
    return source;
}

// ---- the shader text the container remembers -------------------------------
//
// A world load compiles its materials one at a time, and the engine builds the
// same material more than once: once per uniform set, per pass, per dimension.
// When one of those builds cannot link because the two stages declare a uniform
// at different precisions, MatchUniformPrecision below patches the text, links
// again, and puts the guest's text back -- and the next build of the same
// material pays that whole compile, link and recompile cycle again. On a phone
// where each compile is close to a millisecond, that is most of the time a load
// spends in the driver's compiler.
//
// What the patch learned is kept here: the guest's text of the stage, and the
// patched text that made its program link. A later build handing the same text to
// glShaderSource gets the patched version straight away, so the stage compiles
// once and the program links on the first try. The table is keyed on the guest's
// own text, so a build whose partner stage differs finds nothing here and takes
// the old path -- the patch is never applied to text it was not learned on.
// The GL calls all come from the thread that holds the context, so this only
// guards a second guest thread that shares it; the tables are tiny and the lock is
// never held across a driver call.
std::mutex g_shader_text_mutex;

struct ShaderText {
    // The text the guest handed to glShaderSource.
    std::string guest;
    // The text the driver was given: the guest's own, or the patched one.
    std::string placed;
    bool patched = false;
};

// Keyed by shader name and dropped with the shader, so a name the guest reuses
// after deleting it never reads the old text.
std::unordered_map<unsigned, ShaderText> g_shader_text;

struct LearnedRewrite {
    std::string guest;
    std::string patched;
};

// Keyed by the hash of the guest's text. Small on purpose: a session fixes a
// handful of materials, and an entry is only trusted when the full text matches.
std::unordered_map<std::uint64_t, LearnedRewrite> g_shader_rewrites;
constexpr std::size_t kMaxLearnedRewrites = 256;

// Text the driver has already compiled this session, so a compile that repeats it
// is counted as such: the work a cache of the learned text removes.
std::unordered_set<std::uint64_t> g_compiled_texts;
constexpr std::size_t kMaxCompiledTexts = 4096;

// FNV-1a over the whole text. A collision only costs a full-text comparison.
std::uint64_t TextHash(const std::string& text) {
    std::uint64_t hash = 1469598103934665603ULL;
    for (const char byte : text) {
        hash ^= static_cast<unsigned char>(byte);
        hash *= 1099511628211ULL;
    }
    return hash;
}

// The patched text an earlier link learned for this guest text, if any. Caller
// does not hold the lock.
bool FindLearnedRewrite(const std::string& guest, std::string* patched) {
    const std::lock_guard lock(g_shader_text_mutex);
    const auto found = g_shader_rewrites.find(TextHash(guest));
    if (found == g_shader_rewrites.end() || found->second.guest != guest) {
        return false;
    }
    *patched = found->second.patched;
    return true;
}

void RememberShaderText(unsigned shader, const std::string& guest, const std::string& placed,
                        bool patched) {
    const std::lock_guard lock(g_shader_text_mutex);
    ShaderText& text = g_shader_text[shader];
    text.guest = guest;
    text.placed = placed;
    text.patched = patched;
}

void ForgetShaderText(unsigned shader) {
    const std::lock_guard lock(g_shader_text_mutex);
    g_shader_text.erase(shader);
}

// The guest's own text for a shader, as handed to glShaderSource. False when the
// container never saw that call.
bool GuestShaderText(unsigned shader, std::string* guest) {
    const std::lock_guard lock(g_shader_text_mutex);
    const auto found = g_shader_text.find(shader);
    if (found == g_shader_text.end()) {
        return false;
    }
    *guest = found->second.guest;
    return true;
}

// Records that this text is what the driver has to be given for the stage to
// link with the stage it was built against.
void RememberRewrite(const std::string& guest, const std::string& patched) {
    const std::lock_guard lock(g_shader_text_mutex);
    if (g_shader_rewrites.size() >= kMaxLearnedRewrites) {
        return;  // a pathological archive stops learning; it never stops working
    }
    g_shader_rewrites[TextHash(guest)] = LearnedRewrite{guest, patched};
}

// Counts a compile of text the driver had not been given yet.
void NoteCompiledText(const std::string& guest) {
    const std::lock_guard lock(g_shader_text_mutex);
    if (g_compiled_texts.size() >= kMaxCompiledTexts) {
        return;
    }
    if (g_compiled_texts.insert(TextHash(guest)).second) {
        armbat::stats::shader_new_texts.fetch_add(1, std::memory_order_relaxed);
    }
}

}  // namespace

// Runs after every link and costs one status query when it succeeded. When the
// driver refused it and the attached shaders declare one uniform at different
// precisions, declares it at the highest of them the fragment stage supports and
// links again. Either way the shaders end with the guest's source, and a program
// that still does not link ends with the guest's own link, so nothing changes
// outside this bug.
void MatchUniformPrecision(unsigned int program, void (*link)(unsigned int)) {
    static const auto get_program =
        Gl<void (*)(unsigned int, unsigned int, int*)>("glGetProgramiv");
    static const auto get_shader = Gl<void (*)(unsigned int, unsigned int, int*)>("glGetShaderiv");
    static const auto get_attached =
        Gl<void (*)(unsigned int, int, int*, unsigned int*)>("glGetAttachedShaders");
    static const auto get_source =
        Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderSource");
    static const auto set_source =
        Gl<void (*)(unsigned int, int, const char* const*, const int*)>("glShaderSource");
    static const auto compile = Gl<void (*)(unsigned int)>("glCompileShader");
    if (get_program == nullptr || get_shader == nullptr || get_attached == nullptr ||
        get_source == nullptr || set_source == nullptr || compile == nullptr) {
        return;
    }
    // Stays 1 when the query writes nothing: no current context, or a name that
    // is not a program, which raises the same error the link already raised.
    int linked = 1;
    get_program(program, 0x8b82 /* GL_LINK_STATUS */, &linked);
    if (linked != 0) {
        return;
    }

    struct Stage {
        unsigned int shader = 0;
        bool fragment = false;
        std::string source;
        std::vector<UniformDecl> uniforms;
    };
    unsigned int shaders[8] = {};
    int attached = 0;
    get_attached(program, 8, &attached, shaders);
    std::vector<Stage> stages;
    for (int i = 0; i < std::min(attached, 8); ++i) {
        Stage stage;
        stage.shader = shaders[i];
        int compiled = 0;
        int type = 0;
        int length = 0;
        get_shader(stage.shader, 0x8b81 /* GL_COMPILE_STATUS */, &compiled);
        get_shader(stage.shader, 0x8b4f /* GL_SHADER_TYPE */, &type);
        get_shader(stage.shader, 0x8b88 /* GL_SHADER_SOURCE_LENGTH */, &length);
        if (compiled == 0 || length <= 1) {
            return;  // the link failed for another reason, or there is no source to read
        }
        stage.source.resize(static_cast<std::size_t>(length));  // the length counts the terminator
        int written = 0;
        get_source(stage.shader, length, &written, stage.source.data());
        stage.source.resize(static_cast<std::size_t>(std::clamp(written, 0, length - 1)));
        stage.fragment = type == 0x8b30 /* GL_FRAGMENT_SHADER */;
        stage.uniforms = ScanUniforms(stage.source);
        stages.push_back(std::move(stage));
    }

    struct Usage {
        int stages = 0;
        int low = 3;
        int high = 1;
        bool fragment = false;
        bool ambiguous = false;
        std::size_t last_stage = 0;
    };
    std::unordered_map<std::string, Usage> usage;
    for (std::size_t s = 0; s < stages.size(); ++s) {
        for (const UniformDecl& decl : stages[s].uniforms) {
            Usage& use = usage[decl.name];
            if (use.stages > 0 && use.last_stage == s) {
                // Declared twice in one shader: preprocessor branches, and which
                // one the compiler took is not something this can tell.
                use.ambiguous = true;
                continue;
            }
            use.last_stage = s;
            ++use.stages;
            use.low = std::min(use.low, decl.rank);
            use.high = std::max(use.high, decl.rank);
            use.fragment = use.fragment || stages[s].fragment;
        }
    }
    std::unordered_map<std::string, int> wanted;
    for (const auto& [name, use] : usage) {
        if (use.stages > 1 && !use.ambiguous && use.low != use.high) {
            wanted[name] = use.fragment ? std::min(use.high, FragmentHighestRank()) : use.high;
        }
    }
    if (wanted.empty()) {
        return;
    }

    const auto recompile = [](const Stage& stage, const std::string& text) {
        const char* data = text.c_str();
        const int size = static_cast<int>(text.size());
        set_source(stage.shader, 1, &data, &size);
        compile(stage.shader);
        int compiled = 0;
        get_shader(stage.shader, 0x8b81 /* GL_COMPILE_STATUS */, &compiled);
        armbat::stats::shader_recompiles.fetch_add(1, std::memory_order_relaxed);
        return compiled != 0;
    };
    std::vector<std::pair<const Stage*, std::string>> changed;
    bool compiled = true;
    for (const Stage& stage : stages) {
        const std::string text = MatchPrecision(stage.source, stage.uniforms, wanted);
        if (text != stage.source) {
            changed.emplace_back(&stage, text);
            if (!recompile(stage, text)) {
                compiled = false;
                break;
            }
        }
    }
    if (compiled) {
        link(program);
        get_program(program, 0x8b82 /* GL_LINK_STATUS */, &linked);
    }
    // A shader can be attached to other programs too, so it gets back the source
    // the guest gave it. A program already linked keeps its executable when its
    // shaders are recompiled (GLES 2.0.25 section 2.10.3).
    for (const auto& [stage, text] : changed) {
        recompile(*stage, stage->source);
    }
    if (linked != 0) {
        // What made this material link is kept, so the next build of it compiles
        // the patched text once instead of paying the refused link and the two
        // recompiles again. The guest's own text is the key: the patch is only
        // ever applied to the text it was learned on.
        for (const auto& [stage, text] : changed) {
            std::string guest;
            if (GuestShaderText(stage->shader, &guest)) {
                RememberRewrite(guest, text);
                RememberShaderText(stage->shader, guest, stage->source,
                                   stage->source != guest);
            }
        }
        // An archive builds the same material many times over: once per uniform.
        for (const auto& [name, rank] : wanted) {
            if (LogAllowed(("gles-precision:" + name).c_str(), 1)) {
                ARMBAT_LOG_INFO("Armbat",
                                "gles: uniform %s is %s in one stage and %s in the other; "
                                "declaring it %s in both so program %u links",
                                name.c_str(), PrecisionName(usage[name].low),
                                PrecisionName(usage[name].high), PrecisionName(rank), program);
            }
        }
        return;
    }
    // Still refused: the program gets the outcome of the guest's own link back.
    if (compiled) {
        link(program);
    }
    if (LogAllowed("gles-precision-unlinked", 8)) {
        ARMBAT_LOG_WARN("Armbat",
                        "gles: matching uniform precision did not let program %u link; left "
                        "as the guest built it", program);
    }
}

// Draws the container actually handed to the driver, and draws it refused.
//
// A frame with nothing in it is either a draw the container refused or a draw
// the driver ran and painted black; the counters tell the two apart from the
// log instead of from a guess.
std::atomic<std::uint64_t> g_draws_executed{0};
std::atomic<std::uint64_t> g_draws_refused{0};
std::atomic<std::uint64_t> g_draws_vertices{0};

void CountDraw(std::uint64_t vertices, bool executed) {
    if (!executed) {
        const std::uint64_t refused_so_far = g_draws_refused.fetch_add(1, std::memory_order_relaxed) + 1;
        if (refused_so_far % 600 == 0) {
            ARMBAT_LOG_DEBUG("Armbat", "gles: draws refused=%llu executed=%llu",
                            static_cast<unsigned long long>(refused_so_far),
                            static_cast<unsigned long long>(
                                g_draws_executed.load(std::memory_order_relaxed)));
        }
        return;
    }
    g_draws_vertices.fetch_add(vertices, std::memory_order_relaxed);
    // The menu limiter classifies a frame by how much geometry it submitted.
    armbat::lenix::NoteDraw(vertices);
    const std::uint64_t executed_so_far =
        g_draws_executed.fetch_add(1, std::memory_order_relaxed) + 1;
    if (executed_so_far % 600 == 0) {
        ARMBAT_LOG_DEBUG("Armbat", "gles: draws executed=%llu refused=%llu vertices=%llu",
                         static_cast<unsigned long long>(executed_so_far),
                         static_cast<unsigned long long>(
                             g_draws_refused.load(std::memory_order_relaxed)),
                         static_cast<unsigned long long>(
                             g_draws_vertices.load(std::memory_order_relaxed)));
    }
}

// The GL state one process has.
//
// RegisterGlesFunctions creates it and most handlers capture the shared_ptr. The
// three calls the renderer makes for everything it draws are registered through
// AddFast instead, and a captureless lambda is a plain function pointer: with no
// capture to hold the state, they read it from here. Either way the object has to
// outlive every call, and a namespace-scope shared_ptr says that plainly.
std::shared_ptr<GlesState> g_gles_state;

// The registry itself, for the texture uploads: they stage guest pixels through
// it, so a handler that wants to be captureless reads it from here instead.
HleRegistry* g_gles_registry = nullptr;

void RegisterGlesFunctions(HleRegistry& registry) {
    auto state = std::make_shared<GlesState>();
    g_gles_state = state;
    g_gles_registry = &registry;

    // The mechanical entry points first. HleRegistry::Add replaces an existing
    // name, so the hand-written handlers below -- the ones whose pointers, 64-bit
    // values or return buffers need marshalling -- always win.
    RegisterGlesGeneratedFunctions(registry);

    // ---- strings and errors ------------------------------------------------

    registry.Add("glGetString", [&registry, state](HleCall& call) {
        // The query has to come from the library that matches the current
        // context: on a GLES 1.x context the ES2 wrapper answers for a
        // different API surface, or not at all.
        static const auto es2 = Gl<const unsigned char* (*)(unsigned int)>("glGetString");
        static const auto es1 = Gl1<const unsigned char* (*)(unsigned int)>("glGetString");
        const int context_version = CurrentContextVersion();
        const auto function = (context_version == 1 && es1 != nullptr) ? es1 : es2;
        if (function == nullptr) {
            call.Return(0);
            return;
        }
        const unsigned int name = call.Arg(0);
        const unsigned char* text = function(name);
        // GL_EXTENSIONS is answered from the container's own list below, so a
        // driver that has no single extension string (any ES 3.0 context) still
        // gives the guest an answer instead of "no extensions at all".
        if (text == nullptr && name != 0x1f03) {
            call.Return(0);
            return;
        }
        std::string value(text != nullptr ? reinterpret_cast<const char*>(text) : "");
        // The version string tells loaders what to resolve; the extension list
        // is answered from the advertised set (see below), which is the same set
        // glGetStringi enumerates and GL_NUM_EXTENSIONS counts.
        if (name == 0x1f02) {  // GL_VERSION
            // Loaders parse this string to decide which entry points to fetch,
            // so it has to describe the surface this container serves and match
            // GL_MAJOR_VERSION, GL_MINOR_VERSION and the shading language string
            // exactly. The ES 2.0 context path also answers 3.0: engines built
            // against an ES 3 driver call the 3.0 surface unconditionally
            // (Minecraft's screenshot path does exactly that with glReadBuffer),
            // and telling them 2.0 leaves those pointers null.
            //
            // A GLES 1.x context is the exception: it has no shader path, and an
            // engine told it has one takes the ES2 route and dereferences what
            // the context never provided.
            // The context this container creates is 2.0 (see eglCreateContext:
            // the requested client version is clamped to two). An engine told
            // 3.0 builds its renderer for the ES 3 surface -- immutable texture
            // storage, vertex array objects, its own font atlas path -- and then
            // runs it on a 2.0 context: Minecraft PE 1.2.8 drew its whole
            // interface that way and every glyph came out as a flat rectangle.
            // The string has to describe the context that exists.
            // ES 3.0 is the surface this container now creates and serves: a
            // 3.0 context, the core 3.0 entry points below, and the strings
            // that make an engine resolve them. The switch exists because a
            // device whose driver refuses a 3.0 context can be sent back to the
            // 2.0 path without rebuilding (debug.armbat.gles3=0).
            value = context_version == 1 ? "OpenGL ES-CM 1.1 (Armbat)"
                    : context_version >= 3 ? "OpenGL ES 3.0 (Armbat)"
                                           : "OpenGL ES 2.0 (Armbat)";
        } else if (name == 0x8b8c) {  // GL_SHADING_LANGUAGE_VERSION
            // Not a valid query on a GLES 1.x context: the driver answers
            // with an error and a null pointer, and the guest has to see the
            // same answer instead of a version it cannot use.
            if (context_version == 1) {
                call.Return(0);
                return;
            }
            // Must agree with GL_VERSION above, or an engine that reads both
            // concludes the shading language cannot express the API it was told
            // about and falls back to a path the container does not serve.
            value = context_version >= 3 ? "OpenGL ES GLSL ES 3.00"
                                         : "OpenGL ES GLSL ES 1.00";
        } else if (name == 0x1f03) {  // GL_EXTENSIONS
            // The same list glGetStringi enumerates and GL_NUM_EXTENSIONS
            // counts, so every query path agrees whatever the driver answers.
            value.clear();
            for (const std::string& have : AdvertisedExtensions()) {
                if (!value.empty()) {
                    value += ' ';
                }
                value += have;
            }
        }
        const std::lock_guard lock(state->mutex);
        const std::uint32_t cell = StringCellAddress(registry, state->strings[name], value);
        call.Return(cell);
    });
    registry.Add("glGetStringi", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<const unsigned char* (*)(unsigned int, unsigned int)>("glGetStringi");
        if (function == nullptr) {
            call.Return(0);
            return;
        }
        const unsigned int name = call.Arg(0);
        const unsigned int index = call.Arg(1);
        std::string value;
        if (name == 0x1f03) {  // GL_EXTENSIONS
            // The enumerated list is the same filtered list the single-string
            // query answers with and that GL_NUM_EXTENSIONS counts. Handing the
            // guest the driver's own list would advertise entry points and
            // formats this container does not serve.
            const std::vector<std::string> advertised = AdvertisedExtensions();
            if (index >= advertised.size()) {
                call.Return(0);
                return;
            }
            value = advertised[index];
        } else {
            const unsigned char* text = function(name, index);
            if (text == nullptr) {
                call.Return(0);
                return;
            }
            value = reinterpret_cast<const char*>(text);
        }
        const unsigned long long key = (static_cast<unsigned long long>(name) << 32) | index;
        const std::lock_guard lock(state->mutex);
        const std::uint32_t cell =
            StringCellAddress(registry, state->indexed_strings[key], value);
        call.Return(cell);
    });
    registry.Add("glGetError", [state](HleCall& call) {
        static const auto function = Gl<unsigned int (*)(void)>("glGetError");
        if (function == nullptr) {
            call.Return(0u);
            return;
        }
        // The container's own probes take their errors aside instead of dropping
        // them, so the driver may hold nothing while the guest is still owed one.
        // GL keeps the first error, so the older of the two is the answer.
        const unsigned int fresh = function();
        if (fresh != 0) {
            unsigned int expected = 0;
            state->pending_error.value.compare_exchange_strong(expected, fresh);
        }
        call.Return(state->pending_error.value.exchange(0));
    });
    registry.Add("glGetIntegerv", [state](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
        if (function == nullptr) {
            return;
        }
        const std::size_t length = ValueCountQuery(state->pending_error, call.Arg(0)) * sizeof(int);
        int* out = length != 0
                       ? reinterpret_cast<int*>(call.Mapped(call.Arg(1), length))
                       : nullptr;
        if (length != 0 && out == nullptr) {
            RejectBuffer("glGetIntegerv", call.Arg(1), length);
            return;
        }
        // These three answer for the surface the container serves, the way a
        // driver does, and not for the host context the driver happens to run.
        // They have to agree with GL_VERSION and GL_SHADING_LANGUAGE_VERSION
        // above: an engine reads all of them into the caps it validates itself
        // against, and a mismatch sends Unity 5.3 down a path its context does
        // not support (it printed "GPU not supported" and exited on the reverse
        // mismatch).
        const int context_version = CurrentContextVersion();
        switch (call.Arg(0)) {
            case 0x8ca6:  // GL_FRAMEBUFFER_BINDING
                // The container may serve the window from an offscreen frame.
                // The guest bound zero and has to keep hearing zero, or the
                // next engine that asks will treat the window as a foreign
                // target and stop drawing to it.
                function(call.Arg(0), out);
                if (image::IsInternalFramebuffer(static_cast<unsigned>(*out))) {
                    *out = 0;
                }
                return;
            case 0x0d33: {  // GL_MAX_TEXTURE_SIZE
                // The guest sizes its pages from this answer, and every ETC1 page
                // is decoded here on the CPU: a limit above the decoder's own
                // would let an engine pick a page that is then refused. Advertise
                // the one value both halves can honour.
                function(call.Arg(0), out);
                const int limit = Etc1MaxDimension();
                if (*out > limit) {
                    *out = limit;
                }
                return;
            }
            case 0x821b:  // GL_MAJOR_VERSION
                *out = context_version == 1 ? 1 : (context_version >= 3 ? 3 : 2);
                return;
            case 0x821c:  // GL_MINOR_VERSION
                *out = 0;
                return;
            case 0x821d:  // GL_NUM_EXTENSIONS
                // The count has to match what glGetStringi enumerates and what
                // the single-string query returns, or an engine that probes the
                // enumerated path sees no extensions at all.
                *out = static_cast<int>(AdvertisedExtensions().size());
                return;
            case 0x86a2: {  // GL_NUM_COMPRESSED_TEXTURE_FORMATS
                // Same reason as the list below: the count has to include the
                // ETC1 entry this container adds when the driver omits it, and
                // it must be the same number the list can actually hold.
                *out = AdvertisedCompressedFormatCount(state->pending_error);
                return;
            }
            case 0x86a3: {  // GL_COMPRESSED_TEXTURE_FORMATS
                if (out == nullptr) {
                    return;
                }
                // The same vector the count above was derived from, so the guest
                // that sizes its buffer from the count always finds exactly that
                // many entries here, ETC1 included.
                const std::vector<int> formats = AdvertisedCompressedFormats(state->pending_error);
                for (std::size_t i = 0; i < formats.size(); ++i) {
                    out[i] = formats[i];
                }
                return;
            }
            default:
                function(call.Arg(0), out);
                return;
        }
    });
    registry.Add("glGetFloatv", [state](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, float*)>("glGetFloatv");
        if (function == nullptr) {
            return;
        }
        const std::size_t length = ValueCountQuery(state->pending_error, call.Arg(0)) * sizeof(float);
        float* out = length != 0
                         ? reinterpret_cast<float*>(call.Mapped(call.Arg(1), length))
                         : nullptr;
        if (length != 0 && out == nullptr) {
            RejectBuffer("glGetFloatv", call.Arg(1), length);
            return;
        }
        function(call.Arg(0), out);
    });
    registry.Add("glGetBooleanv", [state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned char*)>("glGetBooleanv");
        if (function == nullptr) {
            return;
        }
        const std::size_t length = ValueCountQuery(state->pending_error, call.Arg(0));
        unsigned char* out =
            length != 0
                ? reinterpret_cast<unsigned char*>(call.Mapped(call.Arg(1), length))
                : nullptr;
        if (length != 0 && out == nullptr) {
            RejectBuffer("glGetBooleanv", call.Arg(1), length);
            return;
        }
        function(call.Arg(0), out);
    });
    registry.Add("glGetShaderPrecisionFormat", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*, int*)>("glGetShaderPrecisionFormat");
        if (function == nullptr) {
            return;
        }
        int* range = call.Arg(2) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), 8)) : nullptr;
        int* precision =
            call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), 4)) : nullptr;
        if ((call.Arg(2) != 0 && range == nullptr) ||
            (call.Arg(3) != 0 && precision == nullptr)) {
            RejectBuffer("glGetShaderPrecisionFormat", call.Arg(2), 8);
            return;
        }
        function(call.Arg(0), call.Arg(1), range, precision);
    });

    // ---- state -------------------------------------------------------------

    registry.Add("glEnable", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glEnable");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glDisable", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glDisable");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glIsEnabled", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsEnabled");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glClear", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glClear");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glClearColor", [](HleCall& call) {
        static const auto function = Gl<void (*)(float, float, float, float)>("glClearColor");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3));
        }
    });
    // ES1 fixed-point twin of glClearColor. Untranslated it leaves the clear
    // colour at the context default, which is black.
    registry.Add("glClearColorx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int, int)>("glClearColorx");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glClearDepthf", [](HleCall& call) {
        static const auto function = Gl<void (*)(float)>("glClearDepthf");
        if (function != nullptr) function(FloatArg(call, 0));
    });
    registry.Add("glClearStencil", [](HleCall& call) {
        static const auto function = Gl<void (*)(int)>("glClearStencil");
        if (function != nullptr) function(static_cast<int>(call.Arg(0)));
    });
    registry.Add("glDepthFunc", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glDepthFunc");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glDepthMask", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned char)>("glDepthMask");
        if (function != nullptr) function(static_cast<unsigned char>(call.Arg(0)));
    });
    registry.Add("glDepthRangef", [](HleCall& call) {
        static const auto function = Gl<void (*)(float, float)>("glDepthRangef");
        if (function != nullptr) function(FloatArg(call, 0), FloatArg(call, 1));
    });
    registry.Add("glColorMask", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned char, unsigned char, unsigned char, unsigned char)>("glColorMask");
        if (function != nullptr) {
            function(static_cast<unsigned char>(call.Arg(0)),
                     static_cast<unsigned char>(call.Arg(1)),
                     static_cast<unsigned char>(call.Arg(2)),
                     static_cast<unsigned char>(call.Arg(3)));
        }
    });
    // The guest still believes its window is framebuffer zero, and its
    // viewport, its scissor rectangles and its interface are all written in
    // window pixels. When the container rasterises that window at a fraction of
    // its size -- the upscale setting -- the rectangle has to shrink with it:
    // the pass that stretches the frame back to the panel reads only the corner
    // that was really drawn.
    registry.Add("glViewport", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, int, int, int)>("glViewport");
        if (function == nullptr) {
            return;
        }
        int x = static_cast<int>(call.Arg(0));
        int y = static_cast<int>(call.Arg(1));
        int width = static_cast<int>(call.Arg(2));
        int height = static_cast<int>(call.Arg(3));
        const float scale = WindowScaleFactor();
        if (t_guest_framebuffer == 0) {
            // The pass that stretches the frame back reads exactly the corner
            // that was drawn, so what the guest says it covers is worth
            // recording whether it shrinks or not. A viewport inside one of the
            // guest's own targets says nothing about the window and is left
            // alone.
            int window_width = 0;
            int window_height = 0;
            if (scale < 1.0f && image::WindowSize(&window_width, &window_height) &&
                window_width > 0 && window_height > 0) {
                image::NoteWindowViewport(
                    static_cast<float>(x) * scale / static_cast<float>(window_width),
                    static_cast<float>(y) * scale / static_cast<float>(window_height),
                    static_cast<float>(width) * scale / static_cast<float>(window_width),
                    static_cast<float>(height) * scale / static_cast<float>(window_height));
            } else if (scale >= 1.0f) {
                image::NoteWindowViewport(0.0f, 0.0f, 1.0f, 1.0f);
            }
        }
        if (scale < 1.0f) {
            x = ScaledOffset(x, scale);
            y = ScaledOffset(y, scale);
            width = ScaledLength(width, scale);
            height = ScaledLength(height, scale);
        }
        function(x, y, width, height);
    });
    registry.Add("glScissor", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, int, int, int)>("glScissor");
        if (function == nullptr) {
            return;
        }
        int x = static_cast<int>(call.Arg(0));
        int y = static_cast<int>(call.Arg(1));
        int width = static_cast<int>(call.Arg(2));
        int height = static_cast<int>(call.Arg(3));
        const float scale = WindowScaleFactor();
        if (scale < 1.0f) {
            x = ScaledOffset(x, scale);
            y = ScaledOffset(y, scale);
            width = ScaledLength(width, scale);
            height = ScaledLength(height, scale);
        }
        function(x, y, width, height);
    });
    registry.Add("glBlendFunc", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, unsigned int)>("glBlendFunc");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glBlendFuncSeparate", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, unsigned int)>(
                "glBlendFuncSeparate");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3));
        }
    });
    registry.Add("glBlendEquation", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glBlendEquation");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glBlendEquationSeparate", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glBlendEquationSeparate");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glBlendColor", [](HleCall& call) {
        static const auto function = Gl<void (*)(float, float, float, float)>("glBlendColor");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3));
        }
    });
    registry.Add("glCullFace", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glCullFace");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glFrontFace", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glFrontFace");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glLogicOp", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glLogicOp");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glLineWidth", [](HleCall& call) {
        static const auto function = Gl<void (*)(float)>("glLineWidth");
        if (function != nullptr) function(FloatArg(call, 0));
    });
    registry.Add("glLineWidthx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int)>("glLineWidthx");
        if (function != nullptr) function(static_cast<int>(call.Arg(0)));
    });
    registry.Add("glPolygonOffset", [](HleCall& call) {
        static const auto function = Gl<void (*)(float, float)>("glPolygonOffset");
        if (function != nullptr) function(FloatArg(call, 0), FloatArg(call, 1));
    });
    registry.Add("glPolygonOffsetx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int)>("glPolygonOffsetx");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glHint", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, unsigned int)>("glHint");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.AddFast("glPixelStorei", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function = Gl<void (*)(unsigned int, int)>("glPixelStorei");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)));
        }
        const int value = static_cast<int>(call.Arg(1));
        const std::lock_guard lock(state->mutex);
        switch (call.Arg(0)) {
            case 0x0cf5:  // GL_UNPACK_ALIGNMENT
                state->unpack_alignment = value;
                break;
            case 0x0cf2:  // GL_UNPACK_ROW_LENGTH
                state->unpack_row_length = value;
                break;
            case 0x0cf3:  // GL_UNPACK_SKIP_ROWS
                state->unpack_skip_rows = value;
                break;
            case 0x0cf4:  // GL_UNPACK_SKIP_PIXELS
                state->unpack_skip_pixels = value;
                break;
            case 0x806e:  // GL_UNPACK_IMAGE_HEIGHT
                state->unpack_image_height = value;
                break;
            case 0x806d:  // GL_UNPACK_SKIP_IMAGES
                state->unpack_skip_images = value;
                break;
            case 0x0d05:  // GL_PACK_ALIGNMENT
                state->pack_alignment = value;
                break;
            case 0x0d02:  // GL_PACK_ROW_LENGTH
                state->pack_row_length = value;
                break;
            case 0x0d03:  // GL_PACK_SKIP_ROWS
                state->pack_skip_rows = value;
                break;
            case 0x0d04:  // GL_PACK_SKIP_PIXELS
                state->pack_skip_pixels = value;
                break;
            default:
                break;
        }
    });
    // ES 2.0 has a single read buffer, so there is nothing to select there and
    // the call is a no-op. On an ES 3.0 context it is real state: it decides
    // which attachment glReadPixels and glBlitFramebuffer read from, and an
    // engine that selects GL_COLOR_ATTACHMENT0 for a readback gets the back
    // buffer instead when the selection is dropped.
    registry.Add("glReadBuffer", [](HleCall& call) {
        if (CurrentContextVersion() < 3) {
            return;
        }
        static const auto function = Gl<void (*)(unsigned int)>("glReadBuffer");
        if (function != nullptr) {
            function(call.Arg(0));
        }
    });

    registry.Add("glSampleCoverage", [](HleCall& call) {
        static const auto function = Gl<void (*)(float, unsigned char)>("glSampleCoverage");
        if (function != nullptr) {
            function(FloatArg(call, 0), static_cast<unsigned char>(call.Arg(1)));
        }
    });
    registry.Add("glSampleCoveragex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, unsigned char)>("glSampleCoveragex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<unsigned char>(call.Arg(1)));
        }
    });
    registry.Add("glStencilFunc", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int)>("glStencilFunc");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)), call.Arg(2));
        }
    });
    registry.Add("glStencilFuncSeparate", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, unsigned int)>("glStencilFuncSeparate");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)), call.Arg(3));
        }
    });
    registry.Add("glStencilMask", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glStencilMask");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glStencilMaskSeparate", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glStencilMaskSeparate");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glStencilOp", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int)>("glStencilOp");
        if (function != nullptr) function(call.Arg(0), call.Arg(1), call.Arg(2));
    });
    registry.Add("glStencilOpSeparate", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, unsigned int)>(
                "glStencilOpSeparate");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3));
        }
    });

    registry.Add("glGenBuffers", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, unsigned int*)>("glGenBuffers");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenBuffers", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteBuffers", [&registry, state](HleCall& call) {
        static const auto function = Gl<void (*)(int, const unsigned int*)>("glDeleteBuffers");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteBuffers", call.Arg(1), names, length, count)) {
            return;
        }
        std::vector<std::uint32_t> released;
        if (names.bytes != nullptr) {
            // Deleting a buffer resets every binding to it in this context (ES 2.0
            // section 2.9), and a range still mapped from it has nowhere to go.
            // Stale tracking would turn a guest address into a buffer offset or an
            // offset into a host pointer, and a buffer that reuses the name would
            // inherit the old mapping and index bounds.
            const auto* values = reinterpret_cast<const unsigned int*>(names.bytes);
            const std::lock_guard lock(state->mutex);
            for (int i = 0; i < count; ++i) {
                const unsigned int name = values[i];
                if (name == 0) {
                    continue;  // the driver ignores it, and it is what unbound means
                }
                // Only existing keys are assigned, so the iteration stays valid.
                for (const auto& [target, bound] : state->bindings) {
                    if (bound == name) {
                        SetTrackedBinding(*state, target, 0);
                    }
                }
                if (const auto found = state->mappings.find(name); found != state->mappings.end()) {
                    released.push_back(found->second.cell);
                    state->mappings.erase(found);
                }
                state->index_max.erase(name);
            }
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
        for (const std::uint32_t cell : released) {
            if (cell != 0) {
                registry.ReleaseData(cell);
            }
        }
    });
    registry.AddFast("glBindBuffer", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glBindBuffer");
        static const auto get_integer = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
        if (function == nullptr) {
            return;
        }
        const unsigned int target = call.Arg(0);
        function(target, call.Arg(1));
        // The tracking holds what the driver bound, not what was asked: a refused
        // bind keeps the old binding, and a stale one would turn a guest address
        // into a buffer offset or an offset into a host pointer. The read-back
        // stays -1 when the context lacks the target or there is no context; a
        // name of 2^31 or more reads back negative, so only -1 means unwritten.
        const unsigned int query = BufferBindingQuery(target);
        int bound = -1;
        if (query != 0 && get_integer != nullptr) {
            get_integer(query, &bound);
        }
        if (bound == -1) {
            return;
        }
        const std::lock_guard lock(state->mutex);
        SetTrackedBinding(*state, target, static_cast<std::uint32_t>(bound));
    });
    // The offset and size are GLintptr and GLsizeiptr: 32-bit and signed on the
    // guest, widened with their sign so the driver checks exactly what was passed.
    // No guest memory is involved.
    registry.Add("glBindBufferRange", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, std::intptr_t, std::ptrdiff_t)>(
                "glBindBufferRange");
        if (function == nullptr) {
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), static_cast<std::int32_t>(call.Arg(3)),
                 static_cast<std::int32_t>(call.Arg(4)));
    });
    registry.Add("glBufferData", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, std::ptrdiff_t, const void*, unsigned int)>("glBufferData");
        if (function == nullptr) {
            return;
        }
        const std::ptrdiff_t size = static_cast<std::int32_t>(call.Arg(1));
        if (size < 0) {
            return;
        }
        // `data` is a pointer to the new contents (or null), never an offset.
        // Null is a legal size-only allocation and must stay null instead of
        // being turned into a zero-filled staging block.
        void* data = nullptr;
        if (call.Arg(2) != 0) {
            StagedRead staged(registry, call, call.Arg(2), static_cast<std::size_t>(size));
            if (!staged.ok()) {
                RejectBuffer("glBufferData", call.Arg(2), static_cast<std::size_t>(size));
                return;
            }
            data = staged.bytes();
            function(call.Arg(0), size, data, call.Arg(3));
            UpdateIndexMax(state, call.Arg(0), static_cast<std::size_t>(size), true,
                           static_cast<const std::byte*>(data));
            return;
        }
        function(call.Arg(0), size, nullptr, call.Arg(3));
        UpdateIndexMax(state, call.Arg(0), static_cast<std::size_t>(size), true, nullptr);
    });
    registry.Add("glBufferSubData", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, std::ptrdiff_t, std::ptrdiff_t, const void*)>(
                "glBufferSubData");
        if (function == nullptr) {
            return;
        }
        const std::ptrdiff_t offset = static_cast<std::int32_t>(call.Arg(1));
        const std::ptrdiff_t size = static_cast<std::int32_t>(call.Arg(2));
        if (offset < 0 || size < 0) {
            return;
        }
        StagedRead staged(registry, call, call.Arg(3), static_cast<std::size_t>(size));
        if (!staged.ok()) {
            RejectBuffer("glBufferSubData", call.Arg(3), static_cast<std::size_t>(size));
            return;
        }
        function(call.Arg(0), offset, size, staged.bytes());
        UpdateIndexMax(state, call.Arg(0), static_cast<std::size_t>(size), false,
                       static_cast<const std::byte*>(staged.bytes()));
    });
    registry.Add("glGetBufferParameteriv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetBufferParameteriv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetBufferParameteriv", call.Arg(2), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    // glMapBufferRange hands the guest a pointer into the driver's buffer. That
    // memory is host memory the guest cannot address, so the range is mapped
    // through a staging cell instead: filled from the driver when the guest asked
    // for the old contents, uploaded back on unmap. Answering null here lost
    // everything an engine wrote through the pointer -- dynamic geometry never
    // reached the GPU while every call counter looked healthy.
    registry.Add("glMapBufferRange", [&registry, state](HleCall& call) {
        const unsigned int target = call.Arg(0);
        const std::int64_t offset = static_cast<std::int32_t>(call.Arg(1));
        const std::int64_t length = static_cast<std::int32_t>(call.Arg(2));
        const unsigned int access = call.Arg(3);
        if (offset < 0 || length <= 0 ||
            static_cast<std::uint64_t>(offset) + static_cast<std::uint64_t>(length) >
                0x7fffffffull ||
            length > static_cast<std::int64_t>(kMaxStagedBytes)) {
            call.Return(0);
            return;
        }
        const std::uint32_t cell = registry.AllocateData(static_cast<std::uint32_t>(length));
        if (cell == 0) {
            call.Return(0);
            return;
        }
        auto* staging = static_cast<std::byte*>(registry.Arena().Ptr(cell));
        if (staging == nullptr) {
            registry.ReleaseData(cell);
            call.Return(0);
            return;
        }
        std::memset(staging, 0, static_cast<std::size_t>(length));
        if ((access & 0x0001u) != 0) {  // GL_MAP_READ_BIT
            ReadBackRange(target, static_cast<std::intptr_t>(offset),
                          static_cast<std::intptr_t>(length), staging);
        }
        std::uint32_t replaced = 0;
        {
            const std::lock_guard lock(state->mutex);
            const std::uint32_t owner = TrackedBinding(*state, target);
            GlesState::Mapping& mapping = state->mappings[owner];
            replaced = mapping.cell;
            mapping.cell = cell;
            mapping.offset = static_cast<std::intptr_t>(offset);
            mapping.length = static_cast<std::intptr_t>(length);
            mapping.buffer = owner;
            mapping.target = target;
            mapping.writable = (access & 0x0002u) != 0;  // GL_MAP_WRITE_BIT
        }
        if (replaced != 0) {
            registry.ReleaseData(replaced);
        }
        call.Return(cell);
    });
    registry.Add("glUnmapBuffer", [&registry, state](HleCall& call) {
        const unsigned int target = call.Arg(0);
        GlesState::Mapping mapping;
        unsigned int owner = 0;
        bool mapped = false;
        {
            const std::lock_guard lock(state->mutex);
            if (FindMapping(*state, target, &mapping, &owner)) {
                state->mappings.erase(owner);
                mapped = true;
            }
        }
        if (!mapped || mapping.cell == 0) {
            call.Return(0);  // the driver answers GL_FALSE for an unmapped target
            return;
        }
        if (mapping.writable) {
            UploadMappedRange(registry, *state, target, mapping, 0, mapping.length);
        }
        registry.ReleaseData(mapping.cell);
        call.Return(1);  // GL_TRUE
    });
    registry.Add("glFlushMappedBufferRange", [&registry, state](HleCall& call) {
        const unsigned int target = call.Arg(0);
        const std::intptr_t offset = static_cast<std::int32_t>(call.Arg(1));
        const std::intptr_t length = static_cast<std::int32_t>(call.Arg(2));
        if (offset < 0 || length <= 0) {
            return;
        }
        GlesState::Mapping mapping;
        unsigned int owner = 0;
        bool mapped = false;
        {
            const std::lock_guard lock(state->mutex);
            mapped = FindMapping(*state, target, &mapping, &owner);
        }
        if (!mapped) {
            return;
        }
        // A flushed range has to reach the driver now: an engine that streams
        // geometry maps once, writes, flushes and draws every frame, and only
        // unmaps when the buffer is recycled. Waiting for the unmap left the
        // driver reading the buffer's previous contents, so every dynamic draw
        // came out of zeroed vertices with nothing in the log to show it.
        UploadMappedRange(registry, *state, target, mapping, offset, length);
    });

    // ---- GL_OES_framebuffer_object (GLES 1.x extension) -------------------
    // These names must go through libGLESv1_CM.so: the guest can be running an
    // ES 1.x context, where the OES extension is the API and the GLES 2.0 core
    // entry points are not a valid substitute. Keep the same guest-buffer
    // checks as the core handlers above before passing pointers to the driver.
    registry.Add("glGenFramebuffersOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, unsigned int*)>("glGenFramebuffersOES");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenFramebuffersOES", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteFramebuffersOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, const unsigned int*)>("glDeleteFramebuffersOES");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteFramebuffersOES", call.Arg(1), names, length, count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
    });
    registry.Add("glBindFramebufferOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int)>("glBindFramebufferOES");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
	});
    registry.Add("glIsFramebufferOES", [](HleCall& call) {
        static const auto function = Gl1<unsigned char (*)(unsigned int)>("glIsFramebufferOES");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glCheckFramebufferStatusOES", [](HleCall& call) {
        static const auto function =
            Gl1<unsigned int (*)(unsigned int)>("glCheckFramebufferStatusOES");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glFramebufferTexture2DOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, unsigned int, unsigned int, int)>(
                "glFramebufferTexture2DOES");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3),
                     static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glFramebufferRenderbufferOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, unsigned int, unsigned int)>(
                "glFramebufferRenderbufferOES");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3));
        }
    });
    registry.Add("glGenRenderbuffersOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, unsigned int*)>("glGenRenderbuffersOES");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenRenderbuffersOES", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteRenderbuffersOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, const unsigned int*)>("glDeleteRenderbuffersOES");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteRenderbuffersOES", call.Arg(1), names, length, count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
    });
    registry.Add("glBindRenderbufferOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int)>("glBindRenderbufferOES");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glIsRenderbufferOES", [](HleCall& call) {
        static const auto function =
            Gl1<unsigned char (*)(unsigned int)>("glIsRenderbufferOES");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glRenderbufferStorageOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int, int)>("glRenderbufferStorageOES");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glGetFramebufferAttachmentParameterivOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, unsigned int, int*)>(
                "glGetFramebufferAttachmentParameterivOES");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetFramebufferAttachmentParameterivOES", call.Arg(3), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), out);
    });
    registry.Add("glGetRenderbufferParameterivOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetRenderbufferParameterivOES");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetRenderbufferParameterivOES", call.Arg(2), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });

    registry.Add("glIsBuffer", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsBuffer");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });

    // ---- shaders and programs ---------------------------------------------

    registry.Add("glCreateShader", [](HleCall& call) {
        static const auto function = Gl<unsigned int (*)(unsigned int)>("glCreateShader");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glCreateProgram", [](HleCall& call) {
        static const auto function = Gl<unsigned int (*)(void)>("glCreateProgram");
        const unsigned int program = function != nullptr ? function() : 0;
        static std::atomic<unsigned> seen{0};
        if (seen.fetch_add(1, std::memory_order_relaxed) < 8) {
            ARMBAT_LOG_DEBUG("Armbat", "gles: createProgram -> %u", program);
        }
        if (program == 0) {
            static const auto get_error = Gl<unsigned int (*)(void)>("glGetError");
            ARMBAT_LOG_WARN("Armbat", "gles: createProgram failed, error=0x%x",
                                get_error != nullptr ? get_error() : 0);
        }
        call.Return(program);
    });
    registry.Add("glShaderSource", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const char* const*, const int*)>("glShaderSource");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(1));
        if (count <= 0 || count > 64) {
            return;
        }
        std::vector<std::uint32_t> pointers(static_cast<std::size_t>(count), 0);
        const std::size_t pointer_bytes = pointers.size() * sizeof(std::uint32_t);
        if (!call.CopyIn(call.Arg(2), pointers.data(), pointer_bytes)) {
            RejectBuffer("glShaderSource", call.Arg(2), pointer_bytes);
            return;
        }
        std::vector<int> lengths(static_cast<std::size_t>(count), -1);
        if (call.Arg(3) != 0 &&
            !call.CopyIn(call.Arg(3), lengths.data(), lengths.size() * sizeof(int))) {
            RejectBuffer("glShaderSource", call.Arg(3), lengths.size() * sizeof(int));
            return;
        }
        // The sources are copied so the driver never scans guest memory looking
        // for a terminator it was not promised.
        std::vector<std::string> copies(static_cast<std::size_t>(count));
        std::vector<const char*> strings(static_cast<std::size_t>(count), nullptr);
        std::vector<int> sizes(static_cast<std::size_t>(count), 0);
        for (int i = 0; i < count; ++i) {
            if (pointers[static_cast<std::size_t>(i)] == 0) {
                continue;
            }
            if (lengths[static_cast<std::size_t>(i)] < 0) {
                std::string text;
                if (!call.ReadCString(pointers[static_cast<std::size_t>(i)], text, 1u << 20)) {
                    RejectBuffer("glShaderSource", pointers[static_cast<std::size_t>(i)], 1);
                    return;
                }
                copies[static_cast<std::size_t>(i)] = std::move(text);
            } else {
                const std::size_t length =
                    static_cast<std::size_t>(lengths[static_cast<std::size_t>(i)]);
                const std::byte* source =
                    call.Mapped(pointers[static_cast<std::size_t>(i)], length);
                if (source == nullptr) {
                    RejectBuffer("glShaderSource", pointers[static_cast<std::size_t>(i)], length);
                    return;
                }
                copies[static_cast<std::size_t>(i)].assign(
                    reinterpret_cast<const char*>(source), length);
            }
            strings[static_cast<std::size_t>(i)] = copies[static_cast<std::size_t>(i)].data();
            sizes[static_cast<std::size_t>(i)] =
                static_cast<int>(copies[static_cast<std::size_t>(i)].size());
        }
        // The text the guest handed over, and the text the driver is given. The
        // second is the first unless an earlier link learned how this stage's
        // text has to read for the material to link, which saves a compile and a
        // refused link on every later build of that material.
        std::string guest_text;
        for (int i = 0; i < count; ++i) {
            if (strings[static_cast<std::size_t>(i)] != nullptr) {
                guest_text.append(strings[static_cast<std::size_t>(i)],
                                  static_cast<std::size_t>(sizes[static_cast<std::size_t>(i)]));
            }
        }
        std::string learned;
        if (FindLearnedRewrite(guest_text, &learned) && learned != guest_text) {
            const char* data = learned.data();
            const int size = static_cast<int>(learned.size());
            function(call.Arg(0), 1, &data, &size);
            RememberShaderText(call.Arg(0), guest_text, learned, true);
            armbat::stats::shader_prewritten.fetch_add(1, std::memory_order_relaxed);
            return;
        }
        function(call.Arg(0), count, strings.data(), sizes.data());
        RememberShaderText(call.Arg(0), guest_text, guest_text, false);
    });
    registry.Add("glCompileShader", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glCompileShader");
        if (function == nullptr) {
            return;
        }
        // Counted here rather than through the import profiler, which samples one
        // call in sixteen: a load's compile cost has to be an exact number before
        // anything is done about it.
        const auto started = std::chrono::steady_clock::now();
        function(call.Arg(0));
        armbat::stats::shader_compile_ns.fetch_add(
            static_cast<std::uint64_t>(std::chrono::duration_cast<std::chrono::nanoseconds>(
                                           std::chrono::steady_clock::now() - started)
                                           .count()),
            std::memory_order_relaxed);
        armbat::stats::shader_compiles.fetch_add(1, std::memory_order_relaxed);
        {
            std::string guest;
            if (GuestShaderText(call.Arg(0), &guest)) {
                NoteCompiledText(guest);
            }
        }
        // The verdict is taken here, not when the engine asks: a failed shader
        // is often deleted before its status is queried, and then the only
        // trace left is a subsystem that silently turns itself off.
        static const auto get_shaderiv =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetShaderiv");
        if (get_shaderiv == nullptr) {
            return;
        }
        int status = 1;
        get_shaderiv(call.Arg(0), 0x8b81 /* GL_COMPILE_STATUS */, &status);
        if (status != 0) {
            return;
        }
        static std::atomic<unsigned> reported{0};
        if (reported.fetch_add(1, std::memory_order_relaxed) >= 8) {
            return;
        }
        int type = 0;
        get_shaderiv(call.Arg(0), 0x8b4f /* GL_SHADER_TYPE */, &type);
        char text[1024] = {};
        int written = 0;
        static const auto info_log =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderInfoLog");
        if (info_log != nullptr) {
            info_log(call.Arg(0), static_cast<int>(sizeof(text)), &written, text);
        }
        ARMBAT_LOG_WARN("Armbat", "gles: compile failed shader=%u type=0x%x: %s", call.Arg(0), type,
                        text);
    });
    registry.Add("glReleaseShaderCompiler", [](HleCall&) {
        static const auto function = Gl<void (*)(void)>("glReleaseShaderCompiler");
        if (function != nullptr) function();
    });
    registry.Add("glShaderBinary", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*, unsigned int, const void*, int)>("glShaderBinary");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        const int binary_length = static_cast<int>(call.Arg(4));
        if (count < 0 || count > 4096 || binary_length < 0) {
            return;
        }
        const std::size_t names_length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), names_length);
        const Buffer binary =
            GuestBuffer(call, call.Arg(3), static_cast<std::size_t>(binary_length));
        if (!RequireArray("glShaderBinary", call.Arg(1), names, names_length, count) ||
            !CheckBuffer("glShaderBinary", call.Arg(3), binary,
                         static_cast<std::size_t>(binary_length))) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes), call.Arg(2), binary.bytes,
                 binary_length);
    });
    // The program-binary pair is driver work, not a stub. An engine caches the
    // linked program and reads GL_LINK_STATUS right after loading it, so a
    // handler that silently returns nothing is indistinguishable from a
    // shader that failed to compile. The host driver validates the blob the
    // same way the device does and reports a rejected one through glGetError.
    registry.Add("glProgramBinary", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, const void*, int)>("glProgramBinary");
        if (function == nullptr) {
            return;
        }
        const int length = static_cast<int>(call.Arg(3));
        if (length < 0) {
            return;
        }
        const Buffer binary = GuestBuffer(call, call.Arg(2), static_cast<std::size_t>(length));
        if (!CheckBuffer("glProgramBinary", call.Arg(2), binary,
                         static_cast<std::size_t>(length))) {
            return;
        }
        function(call.Arg(0), call.Arg(1), binary.bytes, length);
    });
    registry.Add("glGetProgramBinary", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, int, int*, unsigned int*, void*)>(
            "glGetProgramBinary");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(1));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(2) != 0
                          ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)))
                          : nullptr;
        unsigned int* format =
            call.Arg(3) != 0
                ? reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(3), sizeof(unsigned int)))
                : nullptr;
        const Buffer binary = GuestBuffer(call, call.Arg(4), static_cast<std::size_t>(size));
        if ((call.Arg(2) != 0 && length == nullptr) || (call.Arg(3) != 0 && format == nullptr) ||
            !CheckBuffer("glGetProgramBinary", call.Arg(4), binary,
                         static_cast<std::size_t>(size))) {
            return;
        }
        function(call.Arg(0), size, length, format, binary.bytes);
    });
    registry.Add("glAttachShader", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glAttachShader");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glDetachShader", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glDetachShader");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glLinkProgram", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glLinkProgram");
        if (function == nullptr) {
            return;
        }
        const auto started = std::chrono::steady_clock::now();
        function(call.Arg(0));
        armbat::stats::shader_link_ns.fetch_add(
            static_cast<std::uint64_t>(std::chrono::duration_cast<std::chrono::nanoseconds>(
                                           std::chrono::steady_clock::now() - started)
                                           .count()),
            std::memory_order_relaxed);
        armbat::stats::shader_links.fetch_add(1, std::memory_order_relaxed);
        MatchUniformPrecision(call.Arg(0), function);
    });
    registry.Add("glValidateProgram", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glValidateProgram");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glUseProgram", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glUseProgram");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glDeleteShader", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glDeleteShader");
        if (function != nullptr) function(call.Arg(0));
        // A name the guest reuses after this must not read the old text.
        ForgetShaderText(call.Arg(0));
    });
    registry.Add("glDeleteProgram", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glDeleteProgram");
        if (function != nullptr) function(call.Arg(0));
    });
    // A shader that fails to compile or link is deleted and the engine silently
    // drops the feature, so the reason has to be read out of the driver while
    // the object still exists.
    registry.Add("glGetShaderiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetShaderiv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetShaderiv", call.Arg(2), sizeof(int));
            return;
        }
        const unsigned int shader = call.Arg(0);
        const unsigned int name = call.Arg(1);
        if (MissingObject(call, shader, "glGetShaderiv")) {
            *out = 0;
            return;
        }
        function(shader, name, out);
        if (name != 0x8b81 /* GL_COMPILE_STATUS */ || *out != 0) {
            return;
        }
        static std::atomic<unsigned> reported{0};
        if (reported.fetch_add(1, std::memory_order_relaxed) >= 8) {
            return;
        }
        char log[1024] = {};
        int written = 0;
        static const auto info_log =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderInfoLog");
        if (info_log != nullptr) {
            info_log(shader, static_cast<int>(sizeof(log)), &written, log);
        }
        ARMBAT_LOG_WARN("Armbat", "gles: shader %u failed: %s", shader, log);
        int length = 0;
        function(shader, 0x8b84 /* GL_INFO_LOG_LENGTH */, &length);
        int source_length = 0;
        function(shader, 0x8b88 /* GL_SHADER_SOURCE_LENGTH */, &source_length);
        if (source_length > 0 && source_length < (1 << 20)) {
            std::string source(static_cast<std::size_t>(source_length), '\0');
            int copied = 0;
            static const auto get_source =
                Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderSource");
            if (get_source != nullptr) {
                get_source(shader, source_length, &copied, source.data());
            }
            ARMBAT_LOG_WARN("Armbat",
                                "gles: shader %u source is %d chars, %s", shader, copied,
                                source.find("#include") == std::string::npos
                                    ? "no include directive reached the driver"
                                    : "include directives were not inlined");
            std::size_t start = 0;
            unsigned line_number = 1;
            while (start < source.size() && line_number <= 400) {
                std::size_t end = source.find('\n', start);
                if (end == std::string::npos) {
                    end = source.size();
                }
                const std::string line = source.substr(start, end - start);
                if (!line.empty()) {
                    ARMBAT_LOG_WARN("Armbat", "gles: %3u | %s",
                                        line_number, line.c_str());
                }
                start = end + 1;
                ++line_number;
            }
        }
    });
    registry.Add("glGetProgramiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetProgramiv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetProgramiv", call.Arg(2), sizeof(int));
            return;
        }
        const unsigned int program = call.Arg(0);
        const unsigned int name = call.Arg(1);
        if (MissingObject(call, program, "glGetProgramiv")) {
            *out = 0;
            return;
        }
        function(program, name, out);
        if (name == 0x8b86 /* GL_ACTIVE_UNIFORMS */ || name == 0x8b89 /* GL_ACTIVE_ATTRIBUTES */
            || program == 0) {
            static std::atomic<unsigned> counted{0};
            if (counted.fetch_add(1, std::memory_order_relaxed) < 24) {
                ARMBAT_LOG_DEBUG("Armbat",
                                    "gles: programiv program=%u name=0x%x -> %d", program, name, *out);
            }
        }
        if (name != 0x8b82 /* GL_LINK_STATUS */ || *out != 0) {
            return;
        }
        static std::atomic<unsigned> reported{0};
        if (reported.fetch_add(1, std::memory_order_relaxed) >= 8) {
            return;
        }
        char log[1024] = {};
        int written = 0;
        static const auto info_log =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetProgramInfoLog");
        if (info_log != nullptr) {
            info_log(program, static_cast<int>(sizeof(log)), &written, log);
        }
        ARMBAT_LOG_WARN("Armbat", "gles: program %u failed: %s caller=%s", program, log,
                        armbat::DescribeGuestAddress(call.Machine().Reg(14)).c_str());
        unsigned int shaders[8] = {};
        int attached = 0;
        static const auto get_attached =
            Gl<void (*)(unsigned int, int, int*, unsigned int*)>("glGetAttachedShaders");
        if (get_attached != nullptr) {
            get_attached(program, 8, &attached, shaders);
        }
        static const auto shader_info =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderInfoLog");
        for (int i = 0; i < attached && i < 8; ++i) {
            char text[1024] = {};
            int size = 0;
            if (shader_info != nullptr) {
                shader_info(shaders[i], static_cast<int>(sizeof(text)), &size, text);
            }
            ARMBAT_LOG_WARN("Armbat", "gles: program %u shader %u: %s",
                                program, shaders[i], text);
        }
    });
    registry.Add("glGetShaderInfoLog", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderInfoLog");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(1));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(2) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)))
                                       : nullptr;
        const Buffer log = GuestBuffer(call, call.Arg(3), static_cast<std::size_t>(size));
        if ((call.Arg(2) != 0 && length == nullptr) ||
            !CheckBuffer("glGetShaderInfoLog", call.Arg(3), log, static_cast<std::size_t>(size))) {
            return;
        }
        function(call.Arg(0), size, length, static_cast<char*>(log.bytes));
    });
    registry.Add("glGetProgramInfoLog", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetProgramInfoLog");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(1));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(2) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)))
                                       : nullptr;
        const Buffer log = GuestBuffer(call, call.Arg(3), static_cast<std::size_t>(size));
        if ((call.Arg(2) != 0 && length == nullptr) ||
            !CheckBuffer("glGetProgramInfoLog", call.Arg(3), log, static_cast<std::size_t>(size))) {
            return;
        }
        function(call.Arg(0), size, length, static_cast<char*>(log.bytes));
    });
    registry.Add("glGetShaderSource", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderSource");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(1));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(2) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)))
                                       : nullptr;
        const Buffer source = GuestBuffer(call, call.Arg(3), static_cast<std::size_t>(size));
        if ((call.Arg(2) != 0 && length == nullptr) ||
            !CheckBuffer("glGetShaderSource", call.Arg(3), source, static_cast<std::size_t>(size))) {
            return;
        }
        function(call.Arg(0), size, length, static_cast<char*>(source.bytes));
    });
    registry.Add("glGetAttachedShaders", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int*, unsigned int*)>("glGetAttachedShaders");
        if (function == nullptr) {
            return;
        }
        const int max_count = static_cast<int>(call.Arg(1));
        if (max_count < 0 || max_count > 65536) {
            return;
        }
        int* count = call.Arg(2) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)))
                                      : nullptr;
        const std::size_t length =
            static_cast<std::size_t>(max_count) * sizeof(unsigned int);
        const Buffer shaders = GuestBuffer(call, call.Arg(3), length);
        if ((call.Arg(2) != 0 && count == nullptr) ||
            !RequireArray("glGetAttachedShaders", call.Arg(3), shaders, length, max_count)) {
            return;
        }
        function(call.Arg(0), max_count, count,
                 static_cast<unsigned int*>(shaders.bytes));
    });
    registry.Add("glGetAttribLocation", [](HleCall& call) {
        static const auto function =
            Gl<int (*)(unsigned int, const char*)>("glGetAttribLocation");
        if (function == nullptr) {
            call.Return(0xffffffffu);
            return;
        }
        std::string name;
        if (!call.ReadCString(call.Arg(1), name, 1024)) {
            call.Return(0xffffffffu);
            return;
        }
        call.Return(static_cast<std::uint32_t>(function(call.Arg(0), name.c_str())));
    });
    registry.Add("glGetUniformLocation", [](HleCall& call) {
        static const auto function =
            Gl<int (*)(unsigned int, const char*)>("glGetUniformLocation");
        if (function == nullptr) {
            call.Return(0xffffffffu);
            return;
        }
        std::string name;
        if (!call.ReadCString(call.Arg(1), name, 1024)) {
            call.Return(0xffffffffu);
            return;
        }
        if (MissingObject(call, call.Arg(0), "glGetUniformLocation")) {
            call.Return(0xffffffffu);
            return;
        }
        call.Return(static_cast<std::uint32_t>(function(call.Arg(0), name.c_str())));
    });
    registry.Add("glBindAttribLocation", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, const char*)>("glBindAttribLocation");
        if (function == nullptr) {
            return;
        }
        std::string name;
        if (!call.ReadCString(call.Arg(2), name, 1024)) {
            return;
        }
        function(call.Arg(0), call.Arg(1), name.c_str());
    });
    registry.Add("glGetActiveAttrib", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, int*, int*, unsigned int*, char*)>(
                "glGetActiveAttrib");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(2));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)))
                                       : nullptr;
        int* components =
            call.Arg(4) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(4), sizeof(int))) : nullptr;
        unsigned int* type =
            call.Arg(5) != 0
                ? reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(5), sizeof(unsigned int)))
                : nullptr;
        const Buffer name = GuestBuffer(call, call.Arg(6), static_cast<std::size_t>(size));
        if ((call.Arg(3) != 0 && length == nullptr) ||
            (call.Arg(4) != 0 && components == nullptr) ||
            (call.Arg(5) != 0 && type == nullptr) ||
            !CheckBuffer("glGetActiveAttrib", call.Arg(6), name, static_cast<std::size_t>(size))) {
            return;
        }
        if (MissingObject(call, call.Arg(0), "glGetActiveAttrib")) {
            if (length != nullptr) *length = 0;
            if (components != nullptr) *components = 0;
            if (type != nullptr) *type = 0;
            if (name.bytes != nullptr) static_cast<char*>(name.bytes)[0] = '\0';
            return;
        }
        function(call.Arg(0), call.Arg(1), size, length, components, type,
                 static_cast<char*>(name.bytes));
    });
    registry.Add("glGetActiveUniform", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, int*, int*, unsigned int*, char*)>(
                "glGetActiveUniform");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(2));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)))
                                       : nullptr;
        int* components =
            call.Arg(4) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(4), sizeof(int))) : nullptr;
        unsigned int* type =
            call.Arg(5) != 0
                ? reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(5), sizeof(unsigned int)))
                : nullptr;
        const Buffer name = GuestBuffer(call, call.Arg(6), static_cast<std::size_t>(size));
        if ((call.Arg(3) != 0 && length == nullptr) ||
            (call.Arg(4) != 0 && components == nullptr) ||
            (call.Arg(5) != 0 && type == nullptr) ||
            !CheckBuffer("glGetActiveUniform", call.Arg(6), name, static_cast<std::size_t>(size))) {
            return;
        }
        if (MissingObject(call, call.Arg(0), "glGetActiveUniform")) {
            if (length != nullptr) *length = 0;
            if (components != nullptr) *components = 0;
            if (type != nullptr) *type = 0;
            if (name.bytes != nullptr) static_cast<char*>(name.bytes)[0] = '\0';
            return;
        }
        function(call.Arg(0), call.Arg(1), size, length, components, type,
                 static_cast<char*>(name.bytes));
        // A render thread was seen re-entering this call and glGetUniformLocation
        // in a tight loop, which is what an enumeration with a bogus bound looks
        // like. Log the start of every enumeration as well as the first few
        // calls, so the beginning of such a loop is not invisible.
        static std::atomic<unsigned> seen{0};
        const unsigned count = seen.fetch_add(1, std::memory_order_relaxed);
        if (count < 8 || call.Arg(1) == 0 || count % (1u << 20) == 0) {
            ARMBAT_LOG_DEBUG("Armbat",
                                "gles: getActiveUniform #%u program=%u index=%u name='%s' length=%d",
                                count, call.Arg(0), call.Arg(1),
                                static_cast<const char*>(name.bytes),
                                length != nullptr ? *length : -1);
        }
    });
    registry.Add("glIsProgram", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsProgram");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glIsShader", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsShader");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });

    // ---- vertex attributes and drawing -------------------------------------

    registry.AddFast("glVertexAttribPointer", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, unsigned char, int, const void*)>(
                "glVertexAttribPointer");
        if (function == nullptr) {
            return;
        }
        const unsigned int index = call.Arg(0);
        const int size = static_cast<int>(call.Arg(1));
        const unsigned int type = call.Arg(2);
        const int stride = static_cast<int>(call.Arg(4));
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        // A bind inside a vertex array object never passes through the table
        // above (see CurrentArrayBuffer).
        buffer = CurrentArrayBuffer(buffer);
        // The driver dereferences the array only at the draw, so the first
        // element is checked here and the range the draw reaches is checked by
        // ValidateDrawArrays.
        const std::size_t element = AttributeElementSize(type);
        const std::size_t first =
            element != 0 && size > 0 ? element * static_cast<std::size_t>(size) : 1;
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(5), buffer, first,
                                        "glVertexAttribPointer", &ok);
        if (!ok) {
            return;
        }
        if (index < state->attribs.size()) {
            const std::lock_guard lock(state->mutex);
            GlesState::ClientArray& array = state->attribs[index];
            array.pointer = call.Arg(5);
            array.buffer = buffer;
            array.size = size;
            array.type = type;
            array.stride = stride;
            RecountClientArrays(*state);
        }
        function(index, size, type, static_cast<unsigned char>(call.Arg(3)), stride, pointer);
    });
    registry.AddFast("glVertexAttribIPointer", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, const void*)>(
                "glVertexAttribIPointer");
        if (function == nullptr) {
            return;
        }
        const unsigned int index = call.Arg(0);
        const int size = static_cast<int>(call.Arg(1));
        const unsigned int type = call.Arg(2);
        const int stride = static_cast<int>(call.Arg(3));
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        buffer = CurrentArrayBuffer(buffer);
        const std::size_t element = AttributeElementSize(type);
        const std::size_t first =
            element != 0 && size > 0 ? element * static_cast<std::size_t>(size) : 1;
        bool ok = true;
        void* pointer =
            OffsetOrPointer(call, call.Arg(4), buffer, first, "glVertexAttribIPointer", &ok);
        if (!ok) {
            return;
        }
        if (index < state->attribs.size()) {
            const std::lock_guard lock(state->mutex);
            GlesState::ClientArray& array = state->attribs[index];
            array.pointer = call.Arg(4);
            array.buffer = buffer;
            array.size = size;
            array.type = type;
            array.stride = stride;
            RecountClientArrays(*state);
        }
        function(index, size, type, stride, pointer);
    });
    registry.AddFast("glEnableVertexAttribArray", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl<void (*)(unsigned int)>("glEnableVertexAttribArray");
        if (function != nullptr) function(call.Arg(0));
        const unsigned int index = call.Arg(0);
        if (index < state->attribs.size()) {
            const std::lock_guard lock(state->mutex);
            state->attribs[index].enabled = true;
            RecountClientArrays(*state);
        }
    });
    registry.AddFast("glDisableVertexAttribArray", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl<void (*)(unsigned int)>("glDisableVertexAttribArray");
        if (function != nullptr) function(call.Arg(0));
        const unsigned int index = call.Arg(0);
        if (index < state->attribs.size()) {
            const std::lock_guard lock(state->mutex);
            state->attribs[index].enabled = false;
            RecountClientArrays(*state);
        }
    });
    registry.Add("glVertexAttrib1f", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, float)>("glVertexAttrib1f");
        if (function != nullptr) function(call.Arg(0), FloatArg(call, 1));
    });
    registry.Add("glVertexAttrib2f", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, float, float)>("glVertexAttrib2f");
        if (function != nullptr) function(call.Arg(0), FloatArg(call, 1), FloatArg(call, 2));
    });
    registry.Add("glVertexAttrib3f", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, float, float, float)>("glVertexAttrib3f");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3));
        }
    });
    registry.Add("glVertexAttrib4f", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, float, float, float, float)>("glVertexAttrib4f");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3),
                     FloatArg(call, 4));
        }
    });
    registry.Add("glVertexAttrib1fv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, const float*)>("glVertexAttrib1fv");
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(1), 4);
        if (!CheckBuffer("glVertexAttrib1fv", call.Arg(1), values, 4)) {
            return;
        }
        function(call.Arg(0), static_cast<const float*>(values.bytes));
    });
    registry.Add("glVertexAttrib2fv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, const float*)>("glVertexAttrib2fv");
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(1), 8);
        if (!CheckBuffer("glVertexAttrib2fv", call.Arg(1), values, 8)) {
            return;
        }
        function(call.Arg(0), static_cast<const float*>(values.bytes));
    });
    registry.Add("glVertexAttrib3fv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, const float*)>("glVertexAttrib3fv");
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(1), 12);
        if (!CheckBuffer("glVertexAttrib3fv", call.Arg(1), values, 12)) {
            return;
        }
        function(call.Arg(0), static_cast<const float*>(values.bytes));
    });
    registry.Add("glVertexAttrib4fv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, const float*)>("glVertexAttrib4fv");
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(1), 16);
        if (!CheckBuffer("glVertexAttrib4fv", call.Arg(1), values, 16)) {
            return;
        }
        function(call.Arg(0), static_cast<const float*>(values.bytes));
    });
    registry.Add("glGetVertexAttribfv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, float*)>("glGetVertexAttribfv");
        if (function == nullptr) {
            return;
        }
        float* out = reinterpret_cast<float*>(call.Mapped(call.Arg(2), 16));
        if (out == nullptr) {
            RejectBuffer("glGetVertexAttribfv", call.Arg(2), 16);
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    registry.Add("glGetVertexAttribiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetVertexAttribiv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), 16));
        if (out == nullptr) {
            RejectBuffer("glGetVertexAttribiv", call.Arg(2), 16);
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    registry.Add("glGetVertexAttribPointerv", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, void**)>("glGetVertexAttribPointerv");
        if (function == nullptr) {
            return;
        }
        std::uint32_t* out = reinterpret_cast<std::uint32_t*>(call.Mapped(call.Arg(2), 4));
        if (out == nullptr) {
            RejectBuffer("glGetVertexAttribPointerv", call.Arg(2), 4);
            return;
        }
        // The host stores a 64-bit pointer here; the guest cell is 32 bits. With
        // a buffer bound the value is an offset and passes through unchanged,
        // otherwise it is an arena address and has to be rebased.
        void* host = nullptr;
        function(call.Arg(0), call.Arg(1), &host);
        std::uint32_t value = 0;
        if (host != nullptr) {
            std::uint32_t buffer = 0;
            {
                const std::lock_guard lock(state->mutex);
                buffer = state->array_buffer;
            }
            if (buffer != 0) {
                value = static_cast<std::uint32_t>(reinterpret_cast<std::uintptr_t>(host));
            } else {
                value = GuestAddress(registry.Arena(), host);
            }
        }
        const std::uint32_t cell = call.Arg(2);
        call.CopyOut(cell, &value, sizeof(value));
    });
    registry.AddFast("glDrawArrays", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl<void (*)(unsigned int, int, int)>("glDrawArrays");
        if (function == nullptr) {
            return;
        }
        const int first = static_cast<int>(call.Arg(1));
        const int count = static_cast<int>(call.Arg(2));
        if (first < 0 || count < 0) {
            return;
        }
        if (count > 0 && HasClientArrays(state)) {
            const std::uint64_t max_index = static_cast<std::uint64_t>(first) +
                                            static_cast<std::uint64_t>(count - 1);
            if (!ValidateDrawArrays(call, state, "glDrawArrays", max_index, true)) {
                CountDraw(0, false);
                return;
            }
        }
        CountDraw(static_cast<std::uint64_t>(count), true);
        function(call.Arg(0), first, count);
    });
    registry.AddFast("glDrawElements", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, const void*)>("glDrawElements");
        static std::atomic<std::uint64_t> seen{0};
        const std::uint64_t visits = seen.fetch_add(1, std::memory_order_relaxed) + 1;
        if (visits % 600 == 0) {
            ARMBAT_LOG_DEBUG("Armbat", "gles: glDrawElements handler visits=%llu resolved=%d",
                             static_cast<unsigned long long>(visits), function != nullptr ? 1 : 0);
        }
        if (function == nullptr) {
            static std::atomic<unsigned> missing{0};
            if (missing.fetch_add(1, std::memory_order_relaxed) < 4) {
                ARMBAT_LOG_ERROR("Armbat", "gles: glDrawElements has no driver symbol");
            }
            return;
        }
        const int count = static_cast<int>(call.Arg(1));
        if (count < 0) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->element_buffer;
        }
        // The last argument of glDrawElements is an offset into the element
        // buffer the current vertex array object holds, not a guest pointer.
        // An engine that binds its indices inside a VAO never passes through
        // the bind this table watches, so the draw arrived as a client array at
        // address zero, was refused as unmapped, and the frame stayed empty.
        // The driver holds the real binding; ask it instead of guessing.
        if (buffer == 0) {
            static const auto get_integer = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
            if (get_integer != nullptr) {
                int binding = 0;
                get_integer(0x8895 /* GL_ELEMENT_ARRAY_BUFFER_BINDING */, &binding);
                buffer = static_cast<std::uint32_t>(binding);
            }
        }
        const std::size_t index_size = IndexSize(call.Arg(2));
        const std::size_t length =
            index_size != 0 ? static_cast<std::size_t>(count) * index_size : 1;
        bool ok = true;
        void* indices = OffsetOrPointer(call, call.Arg(3), buffer, length, "glDrawElements", &ok);
        if (!ok) {
            CountDraw(0, false);
            return;
        }
        // Client-side attributes are read through the indices, so the largest
        // index the draw can reach bounds the range they have to cover. With an
        // element buffer that value comes from the upload-time scan; without
        // one the guest's own index array is read here.
        if (count > 0 && HasClientArrays(state)) {
            bool bounded = false;
            std::uint64_t max_index = 0;
            if (buffer != 0) {
                GlesState::IndexMax bounds;
                bool known = false;
                {
                    const std::lock_guard lock(state->mutex);
                    const auto found = state->index_max.find(buffer);
                    if (found != state->index_max.end()) {
                        bounds = found->second;
                        known = true;
                    }
                }
                if (known) {
                    max_index = index_size == 1 ? bounds.bytes
                                : index_size == 2 ? bounds.shorts
                                                  : bounds.words;
                    bounded = true;
                }
            } else {
                bounded = ScanClientIndices(call, call.Arg(3), count, call.Arg(2), &max_index);
            }
            if (!ValidateDrawArrays(call, state, "glDrawElements", max_index, bounded)) {
                CountDraw(0, false);
                return;
            }
        }
        CountDraw(static_cast<std::uint64_t>(count), true);
        function(call.Arg(0), count, call.Arg(2), indices);
    });

    // ---- superfície ES 3.0 --------------------------------------------------
    // O contexto é criado como 3.0 e as strings dizem isso, então o engine
    // resolve e chama todo este conjunto. Uma função ausente aqui é um ponteiro
    // nulo na tabela do engine -- um crash longe da causa -- por isso o núcleo
    // 3.0 é servido mesmo quando o contexto atual é 2.0.
    registry.Add("glGenVertexArrays", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, unsigned int*)>("glGenVertexArrays");
        if (function == nullptr) return;
        const std::size_t count = call.Arg(0);
        auto* arrays = count != 0
                           ? reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(1), count * 4))
                           : reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(1), 1));
        if (arrays == nullptr && count != 0) {
            RejectBuffer("glGenVertexArrays", call.Arg(1), count * 4);
            return;
        }
        function(static_cast<int>(count), arrays);
    });
    registry.Add("glBindVertexArray", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glBindVertexArray");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glDeleteVertexArrays", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*)>("glDeleteVertexArrays");
        if (function == nullptr) return;
        const std::size_t count = call.Arg(0);
        const auto* arrays = count != 0
                                 ? reinterpret_cast<const unsigned int*>(
                                       call.Mapped(call.Arg(1), count * 4))
                                 : reinterpret_cast<const unsigned int*>(
                                       call.Mapped(call.Arg(1), 1));
        if (arrays == nullptr && count != 0) {
            RejectBuffer("glDeleteVertexArrays", call.Arg(1), count * 4);
            return;
        }
        function(static_cast<int>(count), arrays);
    });
    registry.Add("glIsVertexArray", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsVertexArray");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glDrawArraysInstanced", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int)>("glDrawArraysInstanced");
        if (function != nullptr) {
            armbat::lenix::NoteDraw(static_cast<std::uint64_t>(call.Arg(2)) * call.Arg(3));
            function(call.Arg(0), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glDrawElementsInstanced", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, const void*, int)>(
                "glDrawElementsInstanced");
        if (function != nullptr) {
            armbat::lenix::NoteDraw(static_cast<std::uint64_t>(call.Arg(2)) * call.Arg(4));
            function(call.Arg(0), static_cast<int>(call.Arg(1)), call.Arg(2),
                     reinterpret_cast<const void*>(static_cast<std::uintptr_t>(call.Arg(3))),
                     static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glVertexAttribDivisor", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glVertexAttribDivisor");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glBindBufferBase", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int)>("glBindBufferBase");
        if (function != nullptr) function(call.Arg(0), call.Arg(1), call.Arg(2));
    });
    registry.Add("glBindBufferRange", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, std::int64_t, std::int64_t)>(
                "glBindBufferRange");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3), call.Arg(4));
        }
    });
    registry.Add("glCopyBufferSubData", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, std::int64_t, std::int64_t, std::int64_t)>(
                "glCopyBufferSubData");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3), call.Arg(4));
        }
    });
    registry.Add("glGetBufferSubData", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, std::int64_t, std::int64_t, void*)>(
                "glGetBufferSubData");
        if (function == nullptr) return;
        const std::size_t size = call.Arg(2);
        void* out = size != 0 ? call.Mapped(call.Arg(3), size) : call.Mapped(call.Arg(3), 1);
        if (out == nullptr && size != 0) {
            RejectBuffer("glGetBufferSubData", call.Arg(3), size);
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), out);
    });
    registry.Add("glGetIntegeri_v", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetIntegeri_v");
        if (function == nullptr) return;
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetIntegeri_v", call.Arg(2), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    registry.Add("glGetUniformBlockIndex", [](HleCall& call) {
        static const auto function =
            Gl<unsigned int (*)(unsigned int, const char*)>("glGetUniformBlockIndex");
        std::string name;
        if (function == nullptr || !call.ReadCString(call.Arg(1), name, 1024)) {
            call.Return(0xffffffffu);
            return;
        }
        call.Return(function(call.Arg(0), name.c_str()));
    });
    registry.Add("glUniformBlockBinding", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int)>("glUniformBlockBinding");
        if (function != nullptr) function(call.Arg(0), call.Arg(1), call.Arg(2));
    });
    registry.Add("glGetActiveUniformBlockiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int*)>(
                "glGetActiveUniformBlockiv");
        if (function == nullptr) return;
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int) * 16));
        if (out == nullptr) {
            RejectBuffer("glGetActiveUniformBlockiv", call.Arg(3), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), out);
    });
    registry.Add("glGetActiveUniformBlockName", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, int*, char*)>(
                "glGetActiveUniformBlockName");
        if (function == nullptr) return;
        const std::size_t size = call.Arg(3);
        auto* length = reinterpret_cast<int*>(call.Mapped(call.Arg(4), sizeof(int)));
        char* name = size != 0
                         ? reinterpret_cast<char*>(call.Mapped(call.Arg(5), size))
                         : reinterpret_cast<char*>(call.Mapped(call.Arg(5), 1));
        if (length == nullptr || name == nullptr) {
            RejectBuffer("glGetActiveUniformBlockName", call.Arg(5), size);
            return;
        }
        function(call.Arg(0), call.Arg(1), static_cast<int>(size), length, name);
    });
    registry.Add("glGenSamplers", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, unsigned int*)>("glGenSamplers");
        if (function == nullptr) return;
        const std::size_t count = call.Arg(0);
        auto* samplers = count != 0
                             ? reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(1), count * 4))
                             : reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(1), 1));
        if (samplers == nullptr && count != 0) {
            RejectBuffer("glGenSamplers", call.Arg(1), count * 4);
            return;
        }
        function(static_cast<int>(count), samplers);
    });
    registry.Add("glDeleteSamplers", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*)>("glDeleteSamplers");
        if (function == nullptr) return;
        const std::size_t count = call.Arg(0);
        const auto* samplers = count != 0
                                   ? reinterpret_cast<const unsigned int*>(
                                         call.Mapped(call.Arg(1), count * 4))
                                   : reinterpret_cast<const unsigned int*>(
                                         call.Mapped(call.Arg(1), 1));
        if (samplers == nullptr && count != 0) {
            RejectBuffer("glDeleteSamplers", call.Arg(1), count * 4);
            return;
        }
        function(static_cast<int>(count), samplers);
    });
    registry.Add("glBindSampler", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glBindSampler");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glSamplerParameteri", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int)>("glSamplerParameteri");
        if (function != nullptr) function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
    });
    registry.Add("glSamplerParameterf", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, float)>("glSamplerParameterf");
        if (function == nullptr) return;
        const std::uint32_t bits = call.Arg(2);
        float value = 0.0f;
        std::memcpy(&value, &bits, sizeof(value));
        function(call.Arg(0), call.Arg(1), value);
    });
    registry.Add("glGetSamplerParameteriv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetSamplerParameteriv");
        if (function == nullptr) return;
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int) * 4));
        if (out == nullptr) {
            RejectBuffer("glGetSamplerParameteriv", call.Arg(2), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    registry.Add("glGetVertexAttribIiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetVertexAttribIiv");
        if (function == nullptr) return;
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int) * 4));
        if (out == nullptr) {
            RejectBuffer("glGetVertexAttribIiv", call.Arg(2), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    registry.Add("glGetVertexAttribIuiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int*)>("glGetVertexAttribIuiv");
        if (function == nullptr) return;
        auto* out = reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(2), sizeof(int) * 4));
        if (out == nullptr) {
            RejectBuffer("glGetVertexAttribIuiv", call.Arg(2), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    registry.Add("glVertexAttribI4i", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int)>("glVertexAttribI4i");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glVertexAttribI4ui", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, unsigned int, unsigned int)>(
                "glVertexAttribI4ui");
        if (function != nullptr) function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3), call.Arg(4));
    });
    registry.Add("glVertexAttribI4iv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, const int*)>("glVertexAttribI4iv");
        if (function == nullptr) return;
        const auto* values = reinterpret_cast<const int*>(call.Mapped(call.Arg(1), sizeof(int) * 4));
        if (values == nullptr) {
            RejectBuffer("glVertexAttribI4iv", call.Arg(1), sizeof(int) * 4);
            return;
        }
        function(call.Arg(0), values);
    });
    registry.Add("glVertexAttribI4uiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, const unsigned int*)>("glVertexAttribI4uiv");
        if (function == nullptr) return;
        const auto* values =
            reinterpret_cast<const unsigned int*>(call.Mapped(call.Arg(1), sizeof(int) * 4));
        if (values == nullptr) {
            RejectBuffer("glVertexAttribI4uiv", call.Arg(1), sizeof(int) * 4);
            return;
        }
        function(call.Arg(0), values);
    });
    registry.Add("glGetUniformIndices", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const char* const*, unsigned int*)>(
                "glGetUniformIndices");
        if (function == nullptr) return;
        const std::size_t count = call.Arg(1);
        auto* out = reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(3), count * 4));
        if (out == nullptr) {
            RejectBuffer("glGetUniformIndices", call.Arg(3), count * 4);
            return;
        }
        std::vector<std::string> names(count);
        std::vector<const char*> pointers(count, nullptr);
        for (std::size_t i = 0; i < count; ++i) {
            std::uint32_t address = 0;
            if (call.Mapped(call.Arg(2) + static_cast<std::uint32_t>(i * 4), 4) == nullptr) {
                out[i] = 0xffffffffu;
                continue;
            }
            std::memcpy(&address, call.Mapped(call.Arg(2) + static_cast<std::uint32_t>(i * 4), 4),
                        sizeof(address));
            if (address == 0 || !call.ReadCString(address, names[i], 1024)) {
                out[i] = 0xffffffffu;
                continue;
            }
            pointers[i] = names[i].c_str();
        }
        function(call.Arg(0), static_cast<int>(count), pointers.data(), out);
    });
    registry.Add("glGetActiveUniformsiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const unsigned int*, unsigned int, int*)>(
                "glGetActiveUniformsiv");
        if (function == nullptr) return;
        const std::size_t count = call.Arg(1);
        const auto* indices = count != 0
                                  ? reinterpret_cast<const unsigned int*>(
                                        call.Mapped(call.Arg(2), count * 4))
                                  : reinterpret_cast<const unsigned int*>(
                                        call.Mapped(call.Arg(2), 1));
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(4), count * 4));
        if (indices == nullptr || out == nullptr) {
            RejectBuffer("glGetActiveUniformsiv", call.Arg(4), count * 4);
            return;
        }
        function(call.Arg(0), static_cast<int>(count), indices, call.Arg(3), out);
    });
    registry.Add("glGetProgramResourceIndex", [](HleCall& call) {
        static const auto function =
            Gl<unsigned int (*)(unsigned int, unsigned int, const char*)>(
                "glGetProgramResourceIndex");
        std::string name;
        if (function == nullptr || !call.ReadCString(call.Arg(2), name, 1024)) {
            call.Return(0xffffffffu);
            return;
        }
        call.Return(function(call.Arg(0), call.Arg(1), name.c_str()));
    });
    registry.Add("glGetProgramResourceName", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int, int*, char*)>(
                "glGetProgramResourceName");
        if (function == nullptr) return;
        const std::size_t size = call.Arg(4);
        auto* length = reinterpret_cast<int*>(call.Mapped(call.Arg(5), sizeof(int)));
        char* name = size != 0
                         ? reinterpret_cast<char*>(call.Mapped(call.Arg(6), size))
                         : reinterpret_cast<char*>(call.Mapped(call.Arg(6), 1));
        if (length == nullptr || name == nullptr) {
            RejectBuffer("glGetProgramResourceName", call.Arg(6), size);
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), static_cast<int>(size), length, name);
    });
    registry.Add("glGetProgramResourceiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int, const unsigned int*, int,
                        int*, int*)>("glGetProgramResourceiv");
        if (function == nullptr) return;
        const std::size_t props = call.Arg(4);
        const std::size_t size = call.Arg(6);
        const auto* properties =
            reinterpret_cast<const unsigned int*>(call.Mapped(call.Arg(5), props * 4));
        auto* length = reinterpret_cast<int*>(call.Mapped(call.Arg(7), sizeof(int)));
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(8), size * 4));
        if (properties == nullptr || length == nullptr || out == nullptr) {
            RejectBuffer("glGetProgramResourceiv", call.Arg(8), size * 4);
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), static_cast<int>(props), properties,
                 static_cast<int>(size), length, out);
    });
    registry.Add("glBeginTransformFeedback", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int)>("glBeginTransformFeedback");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glEndTransformFeedback", [](HleCall&) {
        static const auto function = Gl<void (*)()>("glEndTransformFeedback");
        if (function != nullptr) function();
    });
    registry.Add("glBindTransformFeedback", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glBindTransformFeedback");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glGenTransformFeedbacks", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, unsigned int*)>("glGenTransformFeedbacks");
        if (function == nullptr) return;
        const std::size_t count = call.Arg(0);
        auto* ids = reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(1), count * 4));
        if (ids == nullptr && count != 0) {
            RejectBuffer("glGenTransformFeedbacks", call.Arg(1), count * 4);
            return;
        }
        function(static_cast<int>(count), ids);
    });
    registry.Add("glDeleteTransformFeedbacks", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*)>("glDeleteTransformFeedbacks");
        if (function == nullptr) return;
        const std::size_t count = call.Arg(0);
        const auto* ids = reinterpret_cast<const unsigned int*>(call.Mapped(call.Arg(1), count * 4));
        if (ids == nullptr && count != 0) {
            RejectBuffer("glDeleteTransformFeedbacks", call.Arg(1), count * 4);
            return;
        }
        function(static_cast<int>(count), ids);
    });
    registry.Add("glPauseTransformFeedback", [](HleCall&) {
        static const auto function = Gl<void (*)()>("glPauseTransformFeedback");
        if (function != nullptr) function();
    });
    registry.Add("glResumeTransformFeedback", [](HleCall&) {
        static const auto function = Gl<void (*)()>("glResumeTransformFeedback");
        if (function != nullptr) function();
    });
    registry.Add("glIsTransformFeedback", [](HleCall& call) {
        static const auto function =
            Gl<unsigned char (*)(unsigned int)>("glIsTransformFeedback");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    // ---- fixed-function pipeline (GLES 1.x) --------------------------------
    //
    // The guest may ask EGL for a 1.x context; such an engine draws with client
    // arrays and the fixed-function matrix stack instead of shaders. Those
    // entry points exist only in libGLESv1_CM, and their pointer arguments are
    // guest addresses. Leaving them unresolved does not fail loudly: the array
    // stays unset in the driver, and the first glDrawElements reads the vertex
    // array through a null pointer and takes the host process down inside the
    // driver.
    registry.AddFast("glEnableClientState", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function = Gl1<void (*)(unsigned int)>("glEnableClientState");
        if (function != nullptr) {
            function(call.Arg(0));
        }
        const std::lock_guard lock(state->mutex);
        switch (call.Arg(0)) {
            case 0x8074:  // GL_VERTEX_ARRAY
                state->legacy_vertex.enabled = true;
                break;
            case 0x8075:  // GL_NORMAL_ARRAY
                state->legacy_normal.enabled = true;
                break;
            case 0x8076:  // GL_COLOR_ARRAY
                state->legacy_color.enabled = true;
                break;
            case 0x8078:  // GL_TEXTURE_COORD_ARRAY
                state->legacy_texcoord.enabled = true;
                break;
            default:
                break;
        }
        RecountClientArrays(*state);
    });
    registry.AddFast("glDisableClientState", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function = Gl1<void (*)(unsigned int)>("glDisableClientState");
        if (function != nullptr) {
            function(call.Arg(0));
        }
        const std::lock_guard lock(state->mutex);
        switch (call.Arg(0)) {
            case 0x8074:  // GL_VERTEX_ARRAY
                state->legacy_vertex.enabled = false;
                break;
            case 0x8075:  // GL_NORMAL_ARRAY
                state->legacy_normal.enabled = false;
                break;
            case 0x8076:  // GL_COLOR_ARRAY
                state->legacy_color.enabled = false;
                break;
            case 0x8078:  // GL_TEXTURE_COORD_ARRAY
                state->legacy_texcoord.enabled = false;
                break;
            default:
                break;
        }
        RecountClientArrays(*state);
    });
    registry.AddFast("glVertexPointer", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl1<void (*)(int, unsigned int, int, const void*)>("glVertexPointer");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(3), buffer, 1, "glVertexPointer", &ok);
        if (!ok) {
            return;
        }
        // Record the array even when a buffer is bound: the pointer is then an
        // offset, and the zero buffer recorded above would make the draw-time
        // check read guest address 0 and drop every such draw.
        {
            const std::lock_guard lock(state->mutex);
            state->legacy_vertex.pointer = call.Arg(3);
            state->legacy_vertex.buffer = buffer;
            state->legacy_vertex.size = static_cast<int>(call.Arg(0));
            state->legacy_vertex.type = call.Arg(1);
            state->legacy_vertex.stride = static_cast<int>(call.Arg(2));
            RecountClientArrays(*state);
        }
        function(static_cast<int>(call.Arg(0)), call.Arg(1), static_cast<int>(call.Arg(2)),
                 pointer);
    });
    registry.AddFast("glColorPointer", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl1<void (*)(int, unsigned int, int, const void*)>("glColorPointer");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(3), buffer, 1, "glColorPointer", &ok);
        if (!ok) {
            return;
        }
        // Same as the vertex array: with a buffer bound the pointer is an offset,
        // and leaving the array at buffer 0 makes the draw check reject it.
        {
            const std::lock_guard lock(state->mutex);
            state->legacy_color.pointer = call.Arg(3);
            state->legacy_color.buffer = buffer;
            state->legacy_color.size = static_cast<int>(call.Arg(0));
            state->legacy_color.type = call.Arg(1);
            state->legacy_color.stride = static_cast<int>(call.Arg(2));
            RecountClientArrays(*state);
        }
        function(static_cast<int>(call.Arg(0)), call.Arg(1), static_cast<int>(call.Arg(2)),
                 pointer);
    });
    registry.AddFast("glTexCoordPointer", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl1<void (*)(int, unsigned int, int, const void*)>("glTexCoordPointer");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(3), buffer, 1, "glTexCoordPointer", &ok);
        if (!ok) {
            return;
        }
        // Same as the vertex array: with a buffer bound the pointer is an offset.
        {
            const std::lock_guard lock(state->mutex);
            state->legacy_texcoord.pointer = call.Arg(3);
            state->legacy_texcoord.buffer = buffer;
            state->legacy_texcoord.size = static_cast<int>(call.Arg(0));
            state->legacy_texcoord.type = call.Arg(1);
            state->legacy_texcoord.stride = static_cast<int>(call.Arg(2));
            RecountClientArrays(*state);
        }
        function(static_cast<int>(call.Arg(0)), call.Arg(1), static_cast<int>(call.Arg(2)),
                 pointer);
    });
    registry.AddFast("glNormalPointer", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl1<void (*)(unsigned int, int, const void*)>("glNormalPointer");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(2), buffer, 1, "glNormalPointer", &ok);
        if (!ok) {
            return;
        }
        // Same as the vertex array: with a buffer bound the pointer is an offset.
        {
            const std::lock_guard lock(state->mutex);
            state->legacy_normal.pointer = call.Arg(2);
            state->legacy_normal.buffer = buffer;
            state->legacy_normal.size = 3;
            state->legacy_normal.type = call.Arg(0);
            state->legacy_normal.stride = static_cast<int>(call.Arg(1));
            RecountClientArrays(*state);
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), pointer);
    });
    registry.AddFast("glPointSizePointerOES", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl1<void (*)(unsigned int, int, const void*)>("glPointSizePointerOES");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer =
            OffsetOrPointer(call, call.Arg(2), buffer, 1, "glPointSizePointerOES", &ok);
        if (!ok) {
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), pointer);
    });
    // OES_matrix_palette, the skinning path of every GLES1 engine of that era.
    // The Adreno GLES1 driver implements it, but the two pointer setters take
    // guest addresses, so they need the same rebasing as the plain vertex array.
    // Serving them as unknown imports is worse than useless: the array-enabled
    // enum goes through glEnableClientState untouched, so the driver believes
    // the matrix-index array is live while its pointer was never set, and the
    // next draw dereferences it inside the driver and kills the host.
    registry.AddFast("glMatrixIndexPointerOES", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl1<void (*)(int, unsigned int, int, const void*)>("glMatrixIndexPointerOES");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer =
            OffsetOrPointer(call, call.Arg(3), buffer, 1, "glMatrixIndexPointerOES", &ok);
        if (!ok) {
            return;
        }
        function(static_cast<int>(call.Arg(0)), call.Arg(1), static_cast<int>(call.Arg(2)),
                 pointer);
    });
    registry.AddFast("glWeightPointerOES", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl1<void (*)(int, unsigned int, int, const void*)>("glWeightPointerOES");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(3), buffer, 1, "glWeightPointerOES", &ok);
        if (!ok) {
            return;
        }
        function(static_cast<int>(call.Arg(0)), call.Arg(1), static_cast<int>(call.Arg(2)),
                 pointer);
    });
    registry.Add("glCurrentPaletteMatrixOES", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glCurrentPaletteMatrixOES");
        if (function != nullptr) {
            function(call.Arg(0));
        }
    });
    registry.Add("glLoadPaletteFromModelViewMatrixOES", [](HleCall&) {
        static const auto function = Gl1<void (*)()>("glLoadPaletteFromModelViewMatrixOES");
        if (function != nullptr) {
            function();
        }
    });
    registry.Add("glMatrixMode", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glMatrixMode");
        if (function != nullptr) {
            function(call.Arg(0));
        }
    });
    registry.Add("glPushMatrix", [](HleCall&) {
        static const auto function = Gl1<void (*)()>("glPushMatrix");
        if (function != nullptr) {
            function();
        }
    });
    registry.Add("glPopMatrix", [](HleCall&) {
        static const auto function = Gl1<void (*)()>("glPopMatrix");
        if (function != nullptr) {
            function();
        }
    });
    registry.Add("glTranslatef", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float, float, float)>("glTranslatef");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2));
        }
    });
    registry.Add("glRotatef", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float, float, float, float)>("glRotatef");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3));
        }
    });
    registry.Add("glScalef", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float, float, float)>("glScalef");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2));
        }
    });

    // ---- the rest of the fixed-function state ------------------------------
    //
    // A GLES 1.x engine sets up its pipeline with many small state calls between
    // draws: the projection matrix, the texture environment, fog, the colour of
    // the geometry that follows. An entry point that has no stub is not an error
    // the guest can see -- the platform answers zero and the call vanishes -- so
    // a missing glLoadIdentity/glOrthof pair leaves the projection wherever the
    // previous frame left it and the engine draws its next screen in clip space:
    // the window fills with garbage instead of failing. The whole ES 1.1
    // fixed-function surface is forwarded for that reason.
    registry.Add("glLoadIdentity", [](HleCall&) {
        static const auto function = Gl1<void (*)()>("glLoadIdentity");
        if (function != nullptr) {
            function();
        }
    });
    registry.Add("glLoadMatrixf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const float*)>("glLoadMatrixf");
        const float* values = ArrayArg<float, 16>(call, call.Arg(0), "glLoadMatrixf");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glLoadMatrixx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const int*)>("glLoadMatrixx");
        const int* values = ArrayArg<int, 16>(call, call.Arg(0), "glLoadMatrixx");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glMultMatrixf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const float*)>("glMultMatrixf");
        const float* values = ArrayArg<float, 16>(call, call.Arg(0), "glMultMatrixf");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glMultMatrixx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const int*)>("glMultMatrixx");
        const int* values = ArrayArg<int, 16>(call, call.Arg(0), "glMultMatrixx");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glOrthof", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(float, float, float, float, float, float)>("glOrthof");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3),
                     FloatArg(call, 4), FloatArg(call, 5));
        }
    });
    registry.Add("glOrthox", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, int, int, int, int, int)>("glOrthox");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                     static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)));
        }
    });
    registry.Add("glFrustumf", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(float, float, float, float, float, float)>("glFrustumf");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3),
                     FloatArg(call, 4), FloatArg(call, 5));
        }
    });
    registry.Add("glFrustumx", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, int, int, int, int, int)>("glFrustumx");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                     static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)));
        }
    });
    registry.Add("glTranslatex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int)>("glTranslatex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glScalex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int)>("glScalex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glRotatex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int, int)>("glRotatex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glColor4f", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float, float, float, float)>("glColor4f");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3));
        }
    });
    registry.Add("glColor4x", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int, int)>("glColor4x");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glColor4ub", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned char, unsigned char, unsigned char, unsigned char)>(
                "glColor4ub");
        if (function != nullptr) {
            function(static_cast<unsigned char>(call.Arg(0)),
                     static_cast<unsigned char>(call.Arg(1)),
                     static_cast<unsigned char>(call.Arg(2)),
                     static_cast<unsigned char>(call.Arg(3)));
        }
    });
    registry.Add("glNormal3f", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float, float, float)>("glNormal3f");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2));
        }
    });
    registry.Add("glNormal3x", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int)>("glNormal3x");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glShadeModel", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glShadeModel");
        if (function != nullptr) {
            function(call.Arg(0));
        }
    });
    registry.Add("glAlphaFunc", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, float)>("glAlphaFunc");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1));
        }
    });
    registry.Add("glAlphaFuncx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int)>("glAlphaFuncx");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glFogf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, float)>("glFogf");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1));
        }
    });
    registry.Add("glFogx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int)>("glFogx");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glFogfv", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const float*)>("glFogfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(1), "glFogfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glFogxv", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const int*)>("glFogxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(1), "glFogxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glLightModelf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, float)>("glLightModelf");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1));
        }
    });
    registry.Add("glLightModelx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int)>("glLightModelx");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glLightModelfv", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const float*)>("glLightModelfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(1), "glLightModelfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glLightModelxv", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const int*)>("glLightModelxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(1), "glLightModelxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glLightf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, unsigned int, float)>("glLightf");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), FloatArg(call, 2));
        }
    });
    registry.Add("glLightx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, unsigned int, int)>("glLightx");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glLightfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const float*)>("glLightfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(2), "glLightfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glLightxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glLightxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glLightxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glMaterialf", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float)>("glMaterialf");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), FloatArg(call, 2));
        }
    });
    registry.Add("glMaterialx", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glMaterialx");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glMaterialfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const float*)>("glMaterialfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(2), "glMaterialfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glMaterialxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glMaterialxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glMaterialxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glTexEnvi", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glTexEnvi");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexEnvf", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float)>("glTexEnvf");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), FloatArg(call, 2));
        }
    });
    registry.Add("glTexEnvx", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glTexEnvx");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexEnvfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const float*)>("glTexEnvfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(2), "glTexEnvfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glTexEnvxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glTexEnvxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glTexEnvxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glTexEnviv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glTexEnviv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glTexEnviv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glTexGeni", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glTexGeni");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexGenf", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float)>("glTexGenf");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), FloatArg(call, 2));
        }
    });
    registry.Add("glTexGenx", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glTexGenx");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexGenfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const float*)>("glTexGenfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(2), "glTexGenfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glTexGenxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glTexGenxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glTexGenxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glClientActiveTexture", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glClientActiveTexture");
        if (function != nullptr) {
            function(call.Arg(0));
        }
    });
    registry.Add("glMultiTexCoord4f", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, float, float, float, float)>("glMultiTexCoord4f");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3),
                     FloatArg(call, 4));
        }
    });
    registry.Add("glMultiTexCoord4x", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, int, int, int, int)>("glMultiTexCoord4x");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glPointSize", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float)>("glPointSize");
        if (function != nullptr) {
            function(FloatArg(call, 0));
        }
    });
    registry.Add("glPointSizex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int)>("glPointSizex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)));
        }
    });
    registry.Add("glPointParameterf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, float)>("glPointParameterf");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1));
        }
    });
    registry.Add("glPointParameterfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, const float*)>("glPointParameterfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(1), "glPointParameterfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glPointParameterx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int)>("glPointParameterx");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glPointParameterxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, const int*)>("glPointParameterxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(1), "glPointParameterxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glClipPlanef", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const float*)>("glClipPlanef");
        const float* values = ArrayArg<float, 4>(call, call.Arg(1), "glClipPlanef");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glClipPlanex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const int*)>("glClipPlanex");
        const int* values = ArrayArg<int, 4>(call, call.Arg(1), "glClipPlanex");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glDepthRangex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int)>("glDepthRangex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glClearDepthx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int)>("glClearDepthx");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)));
        }
    });

    // ---- uniforms ----------------------------------------------------------

    registry.Add("glUniform1i", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, int)>("glUniform1i");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glUniform2i", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, int, int)>("glUniform2i");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glUniform3i", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, int, int, int)>("glUniform3i");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glUniform4i", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, int, int, int, int)>("glUniform4i");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                     static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glUniform1f", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, float)>("glUniform1f");
        if (function != nullptr) function(static_cast<int>(call.Arg(0)), FloatArg(call, 1));
    });
    registry.Add("glUniform2f", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, float, float)>("glUniform2f");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), FloatArg(call, 1), FloatArg(call, 2));
        }
    });
    registry.Add("glUniform3f", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, float, float, float)>("glUniform3f");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), FloatArg(call, 1), FloatArg(call, 2),
                     FloatArg(call, 3));
        }
    });
    registry.Add("glUniform4f", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, float, float, float, float)>("glUniform4f");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), FloatArg(call, 1), FloatArg(call, 2),
                     FloatArg(call, 3), FloatArg(call, 4));
        }
    });
    // Array uniforms: count is the number of vectors the guest promised, and the
    // driver reads count * components floats.
    const auto uniform_vector = [&registry](const char* name, std::size_t components) {
        using Function = void (*)(int, int, const float*);
        const Function function = Gl<Function>(name);  // resolved once, at registration
        registry.Add(name, [name, function, components](HleCall& call) {
            if (function == nullptr) {
                return;
            }
            const int count = static_cast<int>(call.Arg(1));
            if (count < 0 || count > 65536) {
                return;
            }
            const std::size_t length = static_cast<std::size_t>(count) * components * sizeof(float);
            const Buffer values = GuestBuffer(call, call.Arg(2), length);
            if (!CheckBuffer(name, call.Arg(2), values, length)) {
                return;
            }
            function(static_cast<int>(call.Arg(0)), count,
                     static_cast<const float*>(values.bytes));
        });
    };
    uniform_vector("glUniform1fv", 1);
    uniform_vector("glUniform2fv", 2);
    uniform_vector("glUniform3fv", 3);
    uniform_vector("glUniform4fv", 4);
    const auto uniform_int_vector = [&registry](const char* name, std::size_t components) {
        using Function = void (*)(int, int, const int*);
        const Function function = Gl<Function>(name);  // resolved once, at registration
        registry.Add(name, [name, function, components](HleCall& call) {
            if (function == nullptr) {
                return;
            }
            const int count = static_cast<int>(call.Arg(1));
            if (count < 0 || count > 65536) {
                return;
            }
            const std::size_t length = static_cast<std::size_t>(count) * components * sizeof(int);
            const Buffer values = GuestBuffer(call, call.Arg(2), length);
            if (!CheckBuffer(name, call.Arg(2), values, length)) {
                return;
            }
            function(static_cast<int>(call.Arg(0)), count,
                     static_cast<const int*>(values.bytes));
        });
    };
    uniform_int_vector("glUniform1iv", 1);
    uniform_int_vector("glUniform2iv", 2);
    uniform_int_vector("glUniform3iv", 3);
    uniform_int_vector("glUniform4iv", 4);
    const auto uniform_matrix = [&registry](const char* name, std::size_t edge) {
        using Function = void (*)(int, int, unsigned char, const float*);
        const Function function = Gl<Function>(name);  // resolved once, at registration
        registry.Add(name, [name, function, edge](HleCall& call) {
            if (function == nullptr) {
                return;
            }
            const int count = static_cast<int>(call.Arg(1));
            if (count < 0 || count > 65536) {
                return;
            }
            const std::size_t length =
                static_cast<std::size_t>(count) * edge * edge * sizeof(float);
            const Buffer values = GuestBuffer(call, call.Arg(3), length);
            if (!CheckBuffer(name, call.Arg(3), values, length)) {
                return;
            }
            function(static_cast<int>(call.Arg(0)), count,
                     static_cast<unsigned char>(call.Arg(2)),
                     static_cast<const float*>(values.bytes));
        });
    };
    uniform_matrix("glUniformMatrix2fv", 2);
    uniform_matrix("glUniformMatrix3fv", 3);
    uniform_matrix("glUniformMatrix4fv", 4);
    registry.Add("glGetUniformfv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, float*)>("glGetUniformfv");
        if (function == nullptr) {
            return;
        }
        // A uniform is at most a mat4 here; the arena commits whole pages, so a
        // 16-float window is a safe upper bound for the range check.
        float* out = reinterpret_cast<float*>(call.Mapped(call.Arg(2), 16 * sizeof(float)));
        if (out == nullptr) {
            RejectBuffer("glGetUniformfv", call.Arg(2), 16 * sizeof(float));
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), out);
    });
    registry.Add("glGetUniformiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int*)>("glGetUniformiv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), 16 * sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetUniformiv", call.Arg(2), 16 * sizeof(int));
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), out);
    });

    // ---- textures ----------------------------------------------------------

    registry.Add("glGenTextures", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, unsigned int*)>("glGenTextures");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenTextures", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteTextures", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*)>("glDeleteTextures");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteTextures", call.Arg(1), names, length, count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
    });
    registry.AddFast("glBindTexture", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glBindTexture");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.AddFast("glActiveTexture", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glActiveTexture");
        if (function != nullptr) function(call.Arg(0));
    });
// Sets the unpack state a *packed* copy has to be read with, and restores the
// guest's own parameters afterwards. Nothing is touched when the driver reads
// the guest's buffer directly: there the parameters are the correct ones.
class UnpackDefaults {
public:
    UnpackDefaults(bool needed, const PixelStore& store) : restore_(store) {
        if (!needed) {
            return;
        }
        store_ = Gl<void (*)(unsigned int, int)>("glPixelStorei");
        if (store_ == nullptr) {
            return;
        }
        apply(1, 0, 0, 0);
        active_ = true;
    }

    ~UnpackDefaults() {
        if (active_) {
            apply(restore_.alignment, restore_.row_length, restore_.skip_rows,
                  restore_.skip_pixels);
        }
    }

    UnpackDefaults(const UnpackDefaults&) = delete;
    UnpackDefaults& operator=(const UnpackDefaults&) = delete;

private:
    void apply(int alignment, int row_length, int skip_rows, int skip_pixels) {
        store_(0x0CF5 /* GL_UNPACK_ALIGNMENT */, alignment);
        store_(0x0CF2 /* GL_UNPACK_ROW_LENGTH */, row_length);
        store_(0x0CF4 /* GL_UNPACK_SKIP_ROWS */, skip_rows);
        store_(0x0CF3 /* GL_UNPACK_SKIP_PIXELS */, skip_pixels);
    }

    void (*store_)(unsigned int, int) = nullptr;
    PixelStore restore_;
    bool active_ = false;
};

    registry.AddFast("glTexImage2D", [](HleCall& call) {
        const auto& state = g_gles_state;
        HleRegistry& registry = *g_gles_registry;
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                        const void*)>("glTexImage2D");
        if (function == nullptr) {
            return;
        }
        UploadCost cost;
        const std::size_t bytes = ImageBytes(call.Arg(3), call.Arg(4), 0, call.Arg(6), call.Arg(7));
        PixelStore store;
        std::uint32_t unpack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            store = UnpackStoreLocked(*state);
            unpack_buffer = state->unpack_buffer;
        }
        void* pixels = nullptr;
        std::vector<std::byte>& packed = ImageStaging();
        if (unpack_buffer != 0) {
            // A bound pixel-unpack buffer turns the argument into an offset; the
            // bytes are already on the GPU and no guest memory is involved.
            pixels = BufferOffsetValue(call.Arg(8));
        } else {
            bool failed = false;
            const void* source =
                ImagePixels(registry, call, call.Arg(8), call.Arg(3), call.Arg(4), call.Arg(6),
                            call.Arg(7), store, &packed, &failed);
            if (failed) {
                RejectBuffer("glTexImage2D", call.Arg(8), 1);
                return;
            }
            pixels = const_cast<void*>(source);
            UnpackDefaults defaults(!packed.empty(), store);
            cost.Driver(bytes);
            function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                     static_cast<int>(call.Arg(5)), call.Arg(6), call.Arg(7), pixels);
            return;
        }
        cost.Driver(bytes);
        function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), call.Arg(6), call.Arg(7), pixels);
    });
    registry.AddFast("glTexSubImage2D", [](HleCall& call) {
        const auto& state = g_gles_state;
        HleRegistry& registry = *g_gles_registry;
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                        const void*)>("glTexSubImage2D");
        if (function == nullptr) {
            return;
        }
        PixelStore store;
        std::uint32_t unpack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            store = UnpackStoreLocked(*state);
            unpack_buffer = state->unpack_buffer;
        }
        // glTexSubImage2D(target, level, xoffset, yoffset, width, height, format,
        // type, pixels): the size of the source image comes from width and
        // height, which sit two slots later than in glTexImage2D.
        UploadCost cost;
        const std::size_t bytes = ImageBytes(call.Arg(4), call.Arg(5), 0, call.Arg(6), call.Arg(7));
        void* pixels = nullptr;
        std::vector<std::byte>& packed = ImageStaging();
        if (unpack_buffer != 0) {
            pixels = BufferOffsetValue(call.Arg(8));
        } else {
            bool failed = false;
            const void* source =
                ImagePixels(registry, call, call.Arg(8), call.Arg(4), call.Arg(5), call.Arg(6),
                            call.Arg(7), store, &packed, &failed);
            if (failed) {
                RejectBuffer("glTexSubImage2D", call.Arg(8), 1);
                return;
            }
            pixels = const_cast<void*>(source);
            UnpackDefaults defaults(!packed.empty(), store);
            cost.Driver(bytes);
            function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                     static_cast<int>(call.Arg(5)), call.Arg(6), call.Arg(7), pixels);
            return;
        }
        cost.Driver(bytes);
        function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), call.Arg(6), call.Arg(7), pixels);
    });
    // ---- ES 3.0 texture storage and framebuffer ---------------------------
    // The host driver is ES 3.x and reports that even for the ES 2.0 context the
    // guest asks for. Engines read the version string and therefore reach these
    // calls; forward them so the renderer sees the same surface as on a device.
    registry.Add("glTexStorage2D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, int)>("glTexStorage2D");
        static const auto get_error = Gl<unsigned int (*)()>("glGetError");
        static const auto tex_image =
            Gl<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                        const void*)>("glTexImage2D");
        // glTexStorage2D only takes a *sized* internal format. An engine written
        // against ES 2 keeps passing the unsized one it always used -- GL_RGBA --
        // and the driver answers GL_INVALID_ENUM and allocates nothing. Every
        // glTexSubImage2D that follows is then dropped, and the texture samples
        // as a single flat colour: that is Minecraft PE's whole interface drawn
        // as blank rectangles, and its world textures equally empty.
        unsigned int internal = call.Arg(2);
        unsigned int external = internal;
        switch (internal) {
            case 0x1908: internal = 0x8058; external = 0x1908; break;  // RGBA -> RGBA8
            case 0x1907: internal = 0x8051; external = 0x1907; break;  // RGB -> RGB8
            case 0x1906: internal = 0x803c; external = 0x1906; break;  // ALPHA -> ALPHA8
            case 0x1909: internal = 0x8040; external = 0x1909; break;  // LUMINANCE
            case 0x190a: internal = 0x8045; external = 0x190a; break;  // LUMINANCE_ALPHA
            default: break;
        }
        const int levels = static_cast<int>(call.Arg(1));
        const int width = static_cast<int>(call.Arg(3));
        const int height = static_cast<int>(call.Arg(4));
        if (function != nullptr) {
            if (get_error != nullptr) {
                while (get_error() != 0) {
                }
            }
            function(call.Arg(0), levels, internal, width, height);
            if (get_error == nullptr || get_error() == 0) {
                return;
            }
        }
        // No storage call, or the driver refused it: fall back to allocating the
        // base level through glTexImage2D so the uploads have somewhere to land.
        if (tex_image != nullptr) {
            tex_image(call.Arg(0), 0, static_cast<int>(internal), width, height, 0, external,
                      0x1401 /* GL_UNSIGNED_BYTE */, nullptr);
        }
    });
    registry.Add("glTexStorage3D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, int, int)>(
                "glTexStorage3D");
        if (function == nullptr) return;
        // Same unsized-format translation as glTexStorage2D above.
        unsigned int internal = call.Arg(2);
        switch (internal) {
            case 0x1908: internal = 0x8058; break;
            case 0x1907: internal = 0x8051; break;
            case 0x1906: internal = 0x803c; break;
            case 0x1909: internal = 0x8040; break;
            case 0x190a: internal = 0x8045; break;
            default: break;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), internal,
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)));
    });
    registry.Add("glTexImage3D", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, int, unsigned int,
                        unsigned int, const void*)>("glTexImage3D");
        if (function == nullptr) return;
        PixelStore store;
        std::uint32_t unpack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            store = UnpackStoreLocked(*state);
            unpack_buffer = state->unpack_buffer;
        }
        UploadCost cost;
        const std::size_t bytes =
            ImageBytes(call.Arg(3), call.Arg(4), call.Arg(5), call.Arg(7), call.Arg(8));
        void* pixels = nullptr;
        std::vector<std::byte>& packed = ImageStaging();
        if (unpack_buffer != 0) {
            pixels = BufferOffsetValue(call.Arg(9));
        } else {
            bool failed = false;
            const void* source =
                ImagePixels3D(call, call.Arg(9), call.Arg(3), call.Arg(4), call.Arg(5), call.Arg(7),
                              call.Arg(8), store, &packed, &failed);
            if (failed) {
                RejectBuffer("glTexImage3D", call.Arg(9), 1);
                return;
            }
            pixels = const_cast<void*>(source);
            UnpackDefaults defaults(!packed.empty(), store);
            cost.Driver(bytes);
            function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                     static_cast<int>(call.Arg(5)), static_cast<int>(call.Arg(6)), call.Arg(7),
                     call.Arg(8), pixels);
            return;
        }
        cost.Driver(bytes);
        function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), static_cast<int>(call.Arg(6)), call.Arg(7),
                 call.Arg(8), pixels);
    });
    registry.Add("glTexSubImage3D", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, int, int, unsigned int,
                        unsigned int, const void*)>("glTexSubImage3D");
        if (function == nullptr) return;
        PixelStore store;
        std::uint32_t unpack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            store = UnpackStoreLocked(*state);
            unpack_buffer = state->unpack_buffer;
        }
        UploadCost cost;
        const std::size_t bytes =
            ImageBytes(call.Arg(5), call.Arg(6), call.Arg(7), call.Arg(8), call.Arg(9));
        void* pixels = nullptr;
        std::vector<std::byte>& packed = ImageStaging();
        if (unpack_buffer != 0) {
            pixels = BufferOffsetValue(call.Arg(10));
        } else {
            bool failed = false;
            const void* source = ImagePixels3D(call, call.Arg(10), call.Arg(5), call.Arg(6),
                                               call.Arg(7), call.Arg(8), call.Arg(9), store, &packed,
                                               &failed);
            if (failed) {
                RejectBuffer("glTexSubImage3D", call.Arg(10), 1);
                return;
            }
            pixels = const_cast<void*>(source);
            UnpackDefaults defaults(!packed.empty(), store);
            cost.Driver(bytes);
            function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                     static_cast<int>(call.Arg(5)), static_cast<int>(call.Arg(6)),
                     static_cast<int>(call.Arg(7)), call.Arg(8), call.Arg(9), pixels);
            return;
        }
        cost.Driver(bytes);
        function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), static_cast<int>(call.Arg(6)),
                 static_cast<int>(call.Arg(7)), call.Arg(8), call.Arg(9), pixels);
    });
    registry.Add("glCompressedTexImage3D", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, int, int, int, int,
                        const void*)>("glCompressedTexImage3D");
        if (function == nullptr) return;
        const int size = static_cast<int>(call.Arg(7));
        if (size < 0) return;
        const UploadPixels data(registry, call, state, call.Arg(8),
                                static_cast<std::size_t>(size), "glCompressedTexImage3D");
        if (!data.ok()) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)), call.Arg(2),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), static_cast<int>(call.Arg(6)), size,
                 data.bytes());
    });
    registry.Add("glCompressedTexSubImage3D", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, int, int, unsigned int,
                        int, const void*)>("glCompressedTexSubImage3D");
        if (function == nullptr) return;
        const int size = static_cast<int>(call.Arg(9));
        if (size < 0) return;
        const UploadPixels data(registry, call, state, call.Arg(10),
                                static_cast<std::size_t>(size), "glCompressedTexSubImage3D");
        if (!data.ok()) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                 static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)),
                 static_cast<int>(call.Arg(6)), static_cast<int>(call.Arg(7)),
                 call.Arg(8), size, data.bytes());
    });
    registry.Add("glCopyTexSubImage3D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, int, int, int)>(
                "glCopyTexSubImage3D");
        if (function == nullptr) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                 static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)),
                 static_cast<int>(call.Arg(6)), static_cast<int>(call.Arg(7)),
                 static_cast<int>(call.Arg(8)));
    });
    registry.Add("glFramebufferTextureLayer", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int, int)>(
                "glFramebufferTextureLayer");
        if (function == nullptr) return;
        function(call.Arg(0), call.Arg(1), call.Arg(2), static_cast<int>(call.Arg(3)),
                 static_cast<int>(call.Arg(4)));
    });
    registry.Add("glRenderbufferStorageMultisample", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, int)>(
                "glRenderbufferStorageMultisample");
        if (function == nullptr) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)), call.Arg(2),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)));
    });
    registry.Add("glBlitFramebuffer", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, int, int, int, int, int, int, int, unsigned int,
                        unsigned int)>("glBlitFramebuffer");
        if (function == nullptr) return;
        function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                 static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                 static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)),
                 static_cast<int>(call.Arg(6)), static_cast<int>(call.Arg(7)),
                 call.Arg(8), call.Arg(9));
    });
    registry.Add("glDrawBuffers", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*)>("glDrawBuffers");
        if (function == nullptr) return;
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0) return;
        const Buffer buffers =
            GuestBuffer(call, call.Arg(1), static_cast<std::size_t>(count) * sizeof(unsigned));
        if (!RequireArray("glDrawBuffers", call.Arg(1), buffers,
                          static_cast<std::size_t>(count) * sizeof(unsigned), count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(buffers.bytes));
    });
    // GL_EXT_discard_framebuffer / ES 3.0 invalidation is only advisory: the driver
    // is allowed to throw the contents of the listed attachments away. An engine
    // passes it for a target it will not read again, but the container sits between
    // the engine and the driver and cannot prove that. Unity 5.3 draws its frame
    // into its own target, invalidates it, and composites from that very target in
    // the same frame; forwarding the whole list let the driver drop exactly the
    // pixels the composite samples, and the window presented black while every draw
    // counter looked healthy.
    //
    // Colour stays swallowed for that reason. Depth and stencil do not leave the
    // target as a texture anyone samples, and on a tile-based GPU (every Adreno and
    // Mali) a pass that ends without discarding them writes their tiles back to
    // memory -- which is the bandwidth this hint exists to save. Each of them is
    // forwarded on its own, so a list that also names colour still gets the win
    // without the risk.
    registry.Add("glInvalidateFramebuffer", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, int, const unsigned int*)>(
            "glInvalidateFramebuffer");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(1));
        if (count <= 0 || count > 16) {
            return;
        }
        const Buffer buffers = GuestBuffer(call, call.Arg(2), static_cast<std::size_t>(count) * 4);
        if (!RequireArray("glInvalidateFramebuffer", call.Arg(2), buffers,
                          static_cast<std::size_t>(count) * 4, count)) {
            return;
        }
        unsigned int kept[16] = {};
        const int kept_count = KeepDepthStencil(
            static_cast<const unsigned int*>(buffers.bytes), count, kept);
        if (kept_count == 0) {
            return;
        }
        function(call.Arg(0), kept_count, kept);
    });
    registry.Add("glInvalidateSubFramebuffer", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, int, const unsigned int*, int, int,
                                                 int, int)>("glInvalidateSubFramebuffer");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(1));
        if (count <= 0 || count > 16) {
            return;
        }
        const Buffer buffers = GuestBuffer(call, call.Arg(2), static_cast<std::size_t>(count) * 4);
        if (!RequireArray("glInvalidateSubFramebuffer", call.Arg(2), buffers,
                          static_cast<std::size_t>(count) * 4, count)) {
            return;
        }
        unsigned int kept[16] = {};
        const int kept_count = KeepDepthStencil(
            static_cast<const unsigned int*>(buffers.bytes), count, kept);
        if (kept_count == 0) {
            return;
        }
        function(call.Arg(0), kept_count, kept, static_cast<int>(call.Arg(3)),
                 static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)),
                 static_cast<int>(call.Arg(6)));
    });
    // ---- GL sync objects --------------------------------------------------
    //
    // A GLsync is a driver pointer that the guest keeps in its own structures and
    // hands back, so it never sees the pointer itself: the handle table turns it
    // into an index and every call that takes a sync translates it back. The
    // calls are rare here (one capability probe at startup), but a fence the
    // driver was never told about is a fence that never flushes anything.
    registry.Add("glFenceSync", [](HleCall& call) {
        static const auto function = Gl<void* (*)(unsigned int, unsigned int)>("glFenceSync");
        if (function == nullptr) {
            call.Return(0);
            return;
        }
        call.Return(armbat::RegisterHostHandle(function(call.Arg(0), call.Arg(1))));
    });
    registry.Add("glClientWaitSync", [](HleCall& call) {
        static const auto function =
            Gl<unsigned int (*)(void*, unsigned int, std::uint64_t)>("glClientWaitSync");
        void* sync = armbat::LookupHostHandle(call.Arg(0));
        if (function == nullptr || sync == nullptr) {
            call.Return(0x911a);  // GL_ALREADY_SIGNALED: there is no fence to wait for
            return;
        }
        // GLuint64 arrives as an aligned register pair, low word first.
        const std::uint64_t timeout = static_cast<std::uint64_t>(call.Arg(2)) |
                                      (static_cast<std::uint64_t>(call.Arg(3)) << 32);
        call.Return(function(sync, call.Arg(1), timeout));
    });
    registry.Add("glWaitSync", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(void*, unsigned int, std::uint64_t)>("glWaitSync");
        void* sync = armbat::LookupHostHandle(call.Arg(0));
        if (function == nullptr || sync == nullptr) {
            return;
        }
        const std::uint64_t timeout = static_cast<std::uint64_t>(call.Arg(2)) |
                                      (static_cast<std::uint64_t>(call.Arg(3)) << 32);
        function(sync, call.Arg(1), timeout);
    });
    registry.Add("glDeleteSync", [](HleCall& call) {
        static const auto function = Gl<void (*)(void*)>("glDeleteSync");
        void* sync = armbat::LookupHostHandle(call.Arg(0));
        if (function != nullptr && sync != nullptr) {
            function(sync);
        }
    });
    registry.Add("glIsSync", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(void*)>("glIsSync");
        void* sync = armbat::LookupHostHandle(call.Arg(0));
        call.Return(function != nullptr && sync != nullptr ? function(sync) : 0);
    });
    registry.Add("glGetSynciv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(void*, unsigned int, int, int*, int*)>("glGetSynciv");
        void* sync = armbat::LookupHostHandle(call.Arg(0));
        if (function == nullptr || sync == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(2));
        if (size < 0) {
            return;
        }
        int* length =
            call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)))
                             : nullptr;
        const std::size_t values_length =
            sizeof(int) * static_cast<std::size_t>(size != 0 ? size : 1);
        int* values = call.Arg(4) != 0
                          ? reinterpret_cast<int*>(call.Mapped(call.Arg(4), values_length))
                          : nullptr;
        function(sync, call.Arg(1), size, length, values);
    });
    registry.Add("glGetInternalformativ", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int, int*)>(
                "glGetInternalformativ");
        if (function == nullptr) return;
        const int count = static_cast<int>(call.Arg(3));
        if (count < 0) return;
        int* out = reinterpret_cast<int*>(
            call.Mapped(call.Arg(4), static_cast<std::size_t>(count) * sizeof(int)));
        if (count > 0 && out == nullptr) {
            RejectBuffer("glGetInternalformativ", call.Arg(4),
                         static_cast<std::size_t>(count) * sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), count, out);
    });
    registry.Add("glClearBufferfv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const float*)>("glClearBufferfv");
        if (function == nullptr) return;
        const Buffer value = GuestBuffer(call, call.Arg(2), 4 * sizeof(float));
        if (!CheckBuffer("glClearBufferfv", call.Arg(2), value, 4 * sizeof(float))) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<const float*>(value.bytes));
    });
    registry.Add("glClearBufferiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const int*)>("glClearBufferiv");
        if (function == nullptr) return;
        const Buffer value = GuestBuffer(call, call.Arg(2), 4 * sizeof(int));
        if (!CheckBuffer("glClearBufferiv", call.Arg(2), value, 4 * sizeof(int))) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<const int*>(value.bytes));
    });
    registry.Add("glClearBufferuiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const unsigned int*)>("glClearBufferuiv");
        if (function == nullptr) return;
        const Buffer value = GuestBuffer(call, call.Arg(2), 4 * sizeof(unsigned));
        if (!CheckBuffer("glClearBufferuiv", call.Arg(2), value, 4 * sizeof(unsigned))) {
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<const unsigned int*>(value.bytes));
    });
    registry.Add("glClearBufferfi", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, float, int)>("glClearBufferfi");
        if (function == nullptr) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)), FloatArg(call, 2),
                 static_cast<int>(call.Arg(3)));
    });
    registry.Add("glCompressedTexImage2D", [&registry, state](HleCall& call) {
        const int size = static_cast<int>(call.Arg(6));
        if (size < 0) {
            return;
        }
        const UploadPixels data(registry, call, state, call.Arg(7),
                                static_cast<std::size_t>(size), "glCompressedTexImage2D");
        if (!data.ok()) {
            return;
        }
        // ETC1 is decoded by the container: an old engine ships ETC1 pages, and a
        // newer GPU is not required to accept them. The advertised name is true
        // because this path exists, not because Android promises it.
        // With a pixel unpack buffer bound the argument is an offset inside that
        // buffer object, not a pointer into guest memory. The bytes are read back
        // rather than handed to the driver: a texture needs one representation
        // for its whole life, and an uncompressed update into compressed storage
        // (or the reverse) is not something a driver has to accept. Decoding
        // every ETC1 page here is also what makes the advertised name true on a
        // GPU that has no ETC1 of its own.
        if (call.Arg(2) == kEtc1Rgb8Oes) {
            std::vector<unsigned char> staged;
            const void* source = data.bytes();
            if (!data.cpu()) {
                staged.resize(static_cast<std::size_t>(size));
                if (!ReadBackRange(0x88ec /* GL_PIXEL_UNPACK_BUFFER */,
                                   static_cast<std::intptr_t>(call.Arg(7)),
                                   static_cast<std::intptr_t>(size), staged.data())) {
                    return;
                }
                source = staged.data();
            }
            const std::vector<unsigned char> pixels =
                DecodeEtc1(source, static_cast<std::size_t>(size),
                           static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)));
            static const auto upload =
                Gl<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                            const void*)>("glTexImage2D");
            // ETC1 is advertised on GLES 1.x too, and there the entry point lives
            // in libGLESv1_CM: resolving it through the ES 2 library is a bet on
            // how the driver exports its symbols.
            static const auto upload_legacy =
                Gl1<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                             const void*)>("glTexImage2D");
            const auto upload_fn = CurrentContextVersion() == 1 ? upload_legacy : upload;
            if (pixels.empty() || upload_fn == nullptr) {
                return;
            }
            // The decode is tightly packed; whatever unpack state the guest left
            // behind is not its layout.
            const TightUnpack tight(state);
            upload_fn(call.Arg(0), static_cast<int>(call.Arg(1)), 0x1908 /* GL_RGBA */,
                      static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)), 0,
                      0x1908 /* GL_RGBA */, 0x1401 /* GL_UNSIGNED_BYTE */, pixels.data());
            return;
        }
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, int, int, int, const void*)>(
                "glCompressedTexImage2D");
        if (function == nullptr) {
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), call.Arg(2),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), size, data.bytes());
    });
    registry.Add("glCompressedTexSubImage2D", [&registry, state](HleCall& call) {
        const int size = static_cast<int>(call.Arg(7));
        if (size < 0) {
            return;
        }
        const UploadPixels data(registry, call, state, call.Arg(8),
                                static_cast<std::size_t>(size), "glCompressedTexSubImage2D");
        if (!data.ok()) {
            return;
        }
        // Same decode as glCompressedTexImage2D, uploaded as a rectangle: the
        // sub-image stride is its own width because ETC1 blocks start at its
        // origin. A call that addresses a pixel unpack buffer is read back for
        // the same reason as the image call above.
        if (call.Arg(6) == kEtc1Rgb8Oes) {
            std::vector<unsigned char> staged;
            const void* source = data.bytes();
            if (!data.cpu()) {
                staged.resize(static_cast<std::size_t>(size));
                if (!ReadBackRange(0x88ec /* GL_PIXEL_UNPACK_BUFFER */,
                                   static_cast<std::intptr_t>(call.Arg(8)),
                                   static_cast<std::intptr_t>(size), staged.data())) {
                    return;
                }
                source = staged.data();
            }
            const std::vector<unsigned char> pixels =
                DecodeEtc1(source, static_cast<std::size_t>(size),
                           static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)));
            static const auto upload =
                Gl<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                            const void*)>("glTexSubImage2D");
            static const auto upload_legacy =
                Gl1<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                             const void*)>("glTexSubImage2D");
            const auto upload_fn = CurrentContextVersion() == 1 ? upload_legacy : upload;
            if (pixels.empty() || upload_fn == nullptr) {
                return;
            }
            const TightUnpack tight(state);
            upload_fn(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                      static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                      static_cast<int>(call.Arg(5)), 0x1908 /* GL_RGBA */,
                      0x1401 /* GL_UNSIGNED_BYTE */, pixels.data());
            return;
        }
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, unsigned int, int, const void*)>(
                "glCompressedTexSubImage2D");
        if (function == nullptr) {
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), call.Arg(6), size, data.bytes());
    });
    registry.Add("glCopyTexImage2D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, int, int, int)>("glCopyTexImage2D");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)), call.Arg(2),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                     static_cast<int>(call.Arg(5)), static_cast<int>(call.Arg(6)));
        }
    });
    registry.Add("glCopyTexSubImage2D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, int, int)>("glCopyTexSubImage2D");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                     static_cast<int>(call.Arg(5)), static_cast<int>(call.Arg(6)),
                     static_cast<int>(call.Arg(7)));
        }
    });
    registry.AddFast("glTexParameteri", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int)>("glTexParameteri");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexParameterf", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, float)>("glTexParameterf");
        if (function != nullptr) function(call.Arg(0), call.Arg(1), FloatArg(call, 2));
    });
    registry.Add("glTexParameterfv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, const float*)>("glTexParameterfv");
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(2), 4 * sizeof(float));
        if (!CheckBuffer("glTexParameterfv", call.Arg(2), values, 4 * sizeof(float))) {
            return;
        }
        function(call.Arg(0), call.Arg(1), static_cast<const float*>(values.bytes));
    });
    registry.Add("glTexParameteriv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, const int*)>("glTexParameteriv");
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(2), 4 * sizeof(int));
        if (!CheckBuffer("glTexParameteriv", call.Arg(2), values, 4 * sizeof(int))) {
            return;
        }
        function(call.Arg(0), call.Arg(1), static_cast<const int*>(values.bytes));
    });
    // The fixed-point twin of glTexParameterf. It is not a formatting variant:
    // the driver keeps the filter and wrap modes as real texture state, and a
    // dropped call leaves GL_NEAREST_MIPMAP_LINEAR behind. A title that uploads
    // only level 0 then owns a complete-less texture and samples black.
    registry.Add("glTexParameterx", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glTexParameterx");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexParameterxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glTexParameterxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glTexParameterxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glGetTexParameterxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetTexParameterxv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(2), 4, "glGetTexParameterxv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetTexParameterfv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, float*)>("glGetTexParameterfv");
        if (function == nullptr) {
            return;
        }
        float* out = reinterpret_cast<float*>(call.Mapped(call.Arg(2), 4 * sizeof(float)));
        if (out == nullptr) {
            RejectBuffer("glGetTexParameterfv", call.Arg(2), 4 * sizeof(float));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    registry.Add("glGetTexParameteriv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetTexParameteriv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), 4 * sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetTexParameteriv", call.Arg(2), 4 * sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });

    // ---- GLES 1.x queries ---------------------------------------------------
    //
    // The ES1 getters and their fixed-point twins are the readback side of the
    // fixed-function state above. A title that seeds its own render state from
    // a query and receives nothing puts the defaults back on every frame.
    registry.Add("glGetFixedv", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int*)>("glGetFixedv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(1), FixedQueryCount(call.Arg(0)), "glGetFixedv");
        if (out != nullptr) {
            function(call.Arg(0), out);
        }
    });
    // Client array pointers are guest addresses that the container translates on
    // the way in, so the value the guest could read back is a host pointer it must
    // never see. Answering null is the only answer that cannot be dereferenced
    // into host memory.
    registry.Add("glGetPointerv", [](HleCall& call) {
        int* out = QueryArg<int>(call, call.Arg(1), 1, "glGetPointerv");
        if (out != nullptr) {
            *out = 0;
        }
    });
    registry.Add("glGetClipPlanef", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, float*)>("glGetClipPlanef");
        if (function == nullptr) {
            return;
        }
        float* out = QueryArg<float>(call, call.Arg(1), 4, "glGetClipPlanef");
        if (out != nullptr) {
            function(call.Arg(0), out);
        }
    });
    registry.Add("glGetClipPlanex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int*)>("glGetClipPlanex");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(1), 4, "glGetClipPlanex");
        if (out != nullptr) {
            function(call.Arg(0), out);
        }
    });
    registry.Add("glGetLightfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float*)>("glGetLightfv");
        if (function == nullptr) {
            return;
        }
        float* out = QueryArg<float>(call, call.Arg(2), 4, "glGetLightfv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetLightxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetLightxv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(2), 4, "glGetLightxv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetMaterialfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float*)>("glGetMaterialfv");
        if (function == nullptr) {
            return;
        }
        float* out = QueryArg<float>(call, call.Arg(2), 4, "glGetMaterialfv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetMaterialxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetMaterialxv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(2), 4, "glGetMaterialxv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetTexEnvfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float*)>("glGetTexEnvfv");
        if (function == nullptr) {
            return;
        }
        float* out = QueryArg<float>(call, call.Arg(2), 4, "glGetTexEnvfv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetTexEnviv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetTexEnviv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(2), 4, "glGetTexEnviv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetTexEnvxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetTexEnvxv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(2), 4, "glGetTexEnvxv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.AddFast("glGenerateMipmap", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glGenerateMipmap");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glIsTexture", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsTexture");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });

    // ---- framebuffer objects (core in GLES 2.0) ---------------------------

    registry.Add("glGenFramebuffers", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, unsigned int*)>("glGenFramebuffers");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenFramebuffers", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteFramebuffers", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*)>("glDeleteFramebuffers");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteFramebuffers", call.Arg(1), names, length, count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
    });
    registry.Add("glBindFramebuffer", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glBindFramebuffer");
        if (function == nullptr) {
            return;
        }
        // The window may be an offscreen frame the container interposes so the
        // finished picture can be sharpened on its way to the panel. The guest
        // asked for its window and gets it; only the id underneath differs.
        const unsigned target = call.Arg(0);
        if (target == 0x8D40u /* GL_FRAMEBUFFER */ ||
            target == 0x8CA9u /* GL_DRAW_FRAMEBUFFER */) {
            t_guest_framebuffer = call.Arg(1);
        }
        function(target, image::FramebufferFor(call.Arg(1)));
    });
    registry.Add("glFramebufferTexture2D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, unsigned int, int)>(
                "glFramebufferTexture2D");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3),
                     static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glFramebufferRenderbuffer", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, unsigned int)>(
                "glFramebufferRenderbuffer");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3));
        }
    });
    registry.Add("glCheckFramebufferStatus", [](HleCall& call) {
        static const auto function = Gl<unsigned int (*)(unsigned int)>("glCheckFramebufferStatus");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glIsFramebuffer", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsFramebuffer");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glGenRenderbuffers", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, unsigned int*)>("glGenRenderbuffers");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenRenderbuffers", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteRenderbuffers", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*)>("glDeleteRenderbuffers");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteRenderbuffers", call.Arg(1), names, length, count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
    });
    // ES 3's object factories all share one shape: a count and a guest array of
    // GLuint names the driver fills. The names are the only thing that crosses
    // the boundary, so the handler validates the range and hands the arena
    // pointer over. Without these the shim exports the entry point, the call
    // succeeds, and the engine binds object zero because no name was written.
    {
        const auto add_name_array = [&registry](const char* gen_name, const char* del_name) {
            const auto gen = Gl<void (*)(int, unsigned int*)>(gen_name);
            const auto del = Gl<void (*)(int, const unsigned int*)>(del_name);
            const std::string gen_id = gen_name;
            const std::string del_id = del_name;
            registry.Add(gen_name, [gen, gen_id](HleCall& call) {
                if (gen == nullptr) {
                    return;
                }
                const int count = static_cast<int>(call.Arg(0));
                if (count < 0 || count > 65536) {
                    return;
                }
                const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
                const Buffer out = GuestBuffer(call, call.Arg(1), length);
                if (!RequireArray(gen_id.c_str(), call.Arg(1), out, length, count)) {
                    return;
                }
                gen(count, static_cast<unsigned int*>(out.bytes));
            });
            registry.Add(del_name, [del, del_id](HleCall& call) {
                if (del == nullptr) {
                    return;
                }
                const int count = static_cast<int>(call.Arg(0));
                if (count < 0 || count > 65536) {
                    return;
                }
                const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
                const Buffer names = GuestBuffer(call, call.Arg(1), length);
                if (!RequireArray(del_id.c_str(), call.Arg(1), names, length, count)) {
                    return;
                }
                del(count, static_cast<const unsigned int*>(names.bytes));
            });
        };
        add_name_array("glGenVertexArrays", "glDeleteVertexArrays");
        add_name_array("glGenSamplers", "glDeleteSamplers");
        add_name_array("glGenQueries", "glDeleteQueries");
        add_name_array("glGenTransformFeedbacks", "glDeleteTransformFeedbacks");
        add_name_array("glGenProgramPipelines", "glDeleteProgramPipelines");
    }

    // Unity 5 skins on ES 3 with transform feedback: a vertex pass writes the
    // skinned vertices into a buffer that the draws then read. Without the
    // varyings the program captures nothing, glBeginTransformFeedback fails,
    // and every skinned mesh is drawn from a buffer nothing wrote.
    registry.Add("glTransformFeedbackVaryings", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const char* const*, unsigned int)>(
                "glTransformFeedbackVaryings");
        if (function == nullptr) {
            return;
        }
        // A bound for the copy, not a GL limit: every name takes at least one
        // capture component, and drivers offer few (the spec minimum, 64, on Mali).
        const int count = static_cast<int>(call.Arg(1));
        if (count < 0 || count > 1024) {
            return;
        }
        std::vector<std::uint32_t> pointers(static_cast<std::size_t>(count), 0);
        const std::size_t pointer_bytes = pointers.size() * sizeof(std::uint32_t);
        if (count > 0 && !call.CopyIn(call.Arg(2), pointers.data(), pointer_bytes)) {
            RejectBuffer("glTransformFeedbackVaryings", call.Arg(2), pointer_bytes);
            return;
        }
        std::vector<std::string> names(pointers.size());
        std::vector<const char*> strings(pointers.size(), nullptr);
        for (std::size_t i = 0; i < pointers.size(); ++i) {
            // The cap only stops a read through a name that was never terminated.
            if (!call.ReadCString(pointers[i], names[i], 1u << 12)) {
                RejectBuffer("glTransformFeedbackVaryings", pointers[i], 1);
                return;
            }
            strings[i] = names[i].c_str();
        }
        function(call.Arg(0), count, strings.data(), call.Arg(3));
    });
    registry.Add("glGetTransformFeedbackVarying", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, int*, int*, unsigned int*, char*)>(
                "glGetTransformFeedbackVarying");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(2));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)))
                                       : nullptr;
        int* elements =
            call.Arg(4) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(4), sizeof(int))) : nullptr;
        unsigned int* type =
            call.Arg(5) != 0
                ? reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(5), sizeof(unsigned int)))
                : nullptr;
        const Buffer name = GuestBuffer(call, call.Arg(6), static_cast<std::size_t>(size));
        if ((call.Arg(3) != 0 && length == nullptr) ||
            (call.Arg(4) != 0 && elements == nullptr) ||
            (call.Arg(5) != 0 && type == nullptr) ||
            !CheckBuffer("glGetTransformFeedbackVarying", call.Arg(6), name,
                         static_cast<std::size_t>(size))) {
            return;
        }
        if (MissingObject(call, call.Arg(0), "glGetTransformFeedbackVarying")) {
            if (length != nullptr) *length = 0;
            if (elements != nullptr) *elements = 0;
            if (type != nullptr) *type = 0;
            if (name.bytes != nullptr && size > 0) static_cast<char*>(name.bytes)[0] = '\0';
            return;
        }
        function(call.Arg(0), call.Arg(1), size, length, elements, type,
                 static_cast<char*>(name.bytes));
    });
    registry.Add("glBindRenderbuffer", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glBindRenderbuffer");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glRenderbufferStorage", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, int)>("glRenderbufferStorage");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glIsRenderbuffer", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsRenderbuffer");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glGetFramebufferAttachmentParameteriv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int*)>(
                "glGetFramebufferAttachmentParameteriv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetFramebufferAttachmentParameteriv", call.Arg(3), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), out);
    });
    registry.Add("glGetRenderbufferParameteriv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetRenderbufferParameteriv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetRenderbufferParameteriv", call.Arg(2), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });

    // ---- readback and synchronisation -------------------------------------

    registry.AddFast("glReadPixels", [](HleCall& call) {
        const auto& state = g_gles_state;
        static const auto function =
            Gl<void (*)(int, int, int, int, unsigned int, unsigned int, void*)>("glReadPixels");
        if (function == nullptr) {
            return;
        }
        PixelStore store;
        std::uint32_t pack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            store = PackStoreLocked(*state);
            pack_buffer = state->pack_buffer;
        }
        const std::size_t length = ImageSize(call.Arg(2), call.Arg(3), call.Arg(4), call.Arg(5),
                                             store.alignment, store.row_length, store.skip_rows,
                                             store.skip_pixels);
        const std::size_t checked = length != 0 ? length : 1;
        void* pixels = nullptr;
        if (pack_buffer != 0) {
            // A bound pixel-pack buffer turns the argument into an offset; the
            // driver writes into its own memory and no guest range is involved.
            pixels = BufferOffsetValue(call.Arg(6));
        } else if (call.Arg(6) != 0) {
            // The driver writes the whole image; a range it cannot write end to
            // end has to be refused rather than half-filled.
            pixels = call.Mapped(call.Arg(6), checked);
            if (pixels == nullptr) {
                RejectBuffer("glReadPixels", call.Arg(6), checked);
                return;
            }
        }
        function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                 static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)), call.Arg(4),
                 call.Arg(5), pixels);
    });
    registry.Add("glFlush", [](HleCall&) {
        static const auto function = Gl<void (*)(void)>("glFlush");
        if (function != nullptr) function();
    });
    registry.Add("glFinish", [](HleCall&) {
        static const auto function = Gl<void (*)(void)>("glFinish");
        if (function != nullptr) function();
    });
}

}  // namespace armbat
