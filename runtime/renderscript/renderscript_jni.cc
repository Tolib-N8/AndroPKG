// andropkg: RenderScript (librs_jni) on the CPU: contexts, elements, types, allocations, the built-in
// kernels (kernels.cc) and groups of them. Each call has done its work when it returns, so there is nothing
// to wait for in finish().
//
// An app's own scripts come as LLVM bitcode, which Android compiles on the device: there is no place for that
// here, and loading one fails with the exception Android has for a script its compiler can't take. (Apps built
// for the support library bring their scripts, and RenderScript itself, as native code.) The old graphics part,
// RenderScriptGL, isn't there either.
#include <android/graphics/bitmap.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <log/log.h>
#include <stdlib.h>
#include <string.h>

#include <algorithm>
#include <condition_variable>
#include <deque>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "../media/jni_defaults.h"
#include "kernels.h"

using namespace andropkg_rs;

namespace {

// ---- objects ----

enum class Is { kElement, kType, kAllocation, kScript, kKernel, kField, kGroup, kClosure, kClosures, kSampler };

struct Object {
  explicit Object(Is is) : is(is) {}
  virtual ~Object() = default;
  const Is is;
  std::string name;
};
template <class T>
using Ref = std::shared_ptr<T>;

// Element.DataType
enum { kFloat32 = 2, kUnsigned8 = 8 };

size_t BytesOf(int data_type) {
  static const uint8_t kBytes[] = {0, 2, 4, 8, 1, 2, 4, 8, 1, 2, 4, 8, 1, 2, 2, 2, 64, 36, 16};
  return data_type >= 1000 ? 32 : data_type >= 0 && data_type < static_cast<int>(sizeof kBytes) ? kBytes[data_type] : 0;
}

struct Element : Object {
  static constexpr Is kIs = Is::kElement;
  Element() : Object(kIs) {}
  struct Field {
    Ref<Element> element;
    std::string name;
    int count;
    size_t at;
  };
  int type = 0, kind = 0, n = 1;
  bool normalized = false;
  size_t bytes = 0;  // of one cell
  std::vector<Field> fields;
};

struct Type : Object {
  static constexpr Is kIs = Is::kType;
  Type() : Object(kIs) {}
  Ref<Element> element;
  int x = 0, y = 0, z = 0, yuv = 0;  // (0: there is no such dimension)
  bool mipmaps = false, faces = false;
};

constexpr int kNv21 = 17, kYv12 = 0x32315659;  // ImageFormat

struct Allocation : Object {
  static constexpr Is kIs = Is::kAllocation;
  Allocation() : Object(kIs) {}
  ~Allocation() override {
    if (bitmap != nullptr) ABitmap_releaseRef(bitmap);
    else free(data);
    if (window != nullptr) ANativeWindow_release(window);
  }

  /// A mipmap level; of YUV: luma, U and V.
  struct Level {
    int x, y, z;
    size_t at, stride, plane;
  };

  /// The memory: its own, or, with `b`, that of a bitmap, so that what is written is in the bitmap at once.
  bool Create(Ref<Type> t, ABitmap* b = nullptr) {
    type = std::move(t);
    int x = type->x, y = std::max(1, type->y), z = std::max(1, type->z);
    size_t size = 0;
    auto add = [&](int lx, int ly, int lz, size_t stride) {
      levels.push_back({lx, ly, lz, size, stride, stride * ly});
      size += stride * ly * lz;
    };
    auto row = [&](size_t bytes) { return (bytes + 15) & ~static_cast<size_t>(15); };
    add(x, y, z, row(x * type->element->bytes));
    if (type->yuv != 0) {
      const size_t luma = levels[0].stride;
      const int cx = (x + 1) / 2, cy = (y + 1) / 2;
      if (type->yuv == kYv12) {
        add(cx, cy, 1, row(luma / 2));
        add(cx, cy, 1, row(luma / 2));
        std::swap(levels[1].at, levels[2].at);  // V comes first
      } else {
        add(cx, cy, 1, luma);
        levels.push_back(levels[1]);
        levels[1].at++;
        chroma_step = 2;
      }
    } else if (type->mipmaps) {
      while (x > 1 || y > 1 || z > 1) {
        x = std::max(1, x / 2), y = std::max(1, y / 2), z = std::max(1, z / 2);
        add(x, y, z, row(x * type->element->bytes));
      }
    }
    face_bytes = size;
    if (b != nullptr) {
      bitmap = b;
      levels[0].stride = ABitmap_getInfo(b).stride;
      data = static_cast<uint8_t*>(ABitmap_getPixels(b));
    } else {
      data = static_cast<uint8_t*>(calloc(type->faces ? 6 : 1, std::max<size_t>(size, 1)));
    }
    return data != nullptr;
  }

  uint8_t* at(int level, int face = 0, int x = 0, int y = 0, int z = 0) const {
    const Level& l = levels[level];
    return data + face * face_bytes + l.at + z * l.plane + y * l.stride + x * type->element->bytes;
  }
  /// After each change: what has been drawn of a bitmap is not to be taken from the GPU's copy.
  void Changed() {
    if (bitmap != nullptr) ABitmap_notifyPixelsChanged(bitmap);
  }

  Ref<Type> type;
  std::vector<Level> levels;
  size_t face_bytes = 0;
  int chroma_step = 1;
  uint8_t* data = nullptr;
  ABitmap* bitmap = nullptr;
  ANativeWindow* window = nullptr;
};

struct Script : Object {
  static constexpr Is kIs = Is::kScript;
  Script() : Object(kIs) {}
  const float* floats(int slot) const { return reinterpret_cast<const float*>(values.at(slot).data()); }
  void set(int slot, const void* p, size_t n) {
    auto it = values.find(slot);  // (made with the script, in the size the kernel reads)
    if (it != values.end()) memcpy(it->second.data(), p, std::min(n, it->second.size()));
  }
  int intrinsic = 0;
  std::map<int, std::vector<uint8_t>> values;
  std::map<int, Ref<Allocation>> objects;
};

struct Kernel : Object {
  static constexpr Is kIs = Is::kKernel;
  Kernel() : Object(kIs) {}
  Ref<Script> script;
  int slot = 0;
};
struct Field : Object {
  static constexpr Is kIs = Is::kField;
  Field() : Object(kIs) {}
  Ref<Script> script;
  int slot = 0;
};

/// ScriptGroup.Builder's: kernels, and what goes from one to the next.
struct Group : Object {
  static constexpr Is kIs = Is::kGroup;
  Group() : Object(kIs) {}
  struct Link {
    Ref<Kernel> from, to;  // to a kernel's input,
    Ref<Field> field;      // or to a variable of its script
    Ref<Allocation> memory;
  };
  std::vector<Ref<Kernel>> kernels;  // each after those it takes something from
  std::vector<Link> links;
  std::map<Kernel*, Ref<Allocation>> in, out;
};

/// ScriptGroup.Builder2's: a kernel with all it is called with.
struct Closure : Object {
  static constexpr Is kIs = Is::kClosure;
  Closure() : Object(kIs) {}
  struct Global {
    Ref<Field> field;
    Ref<Allocation> object;
    int64_t value;
    int bytes;  // (-1: an object)
  };
  Ref<Kernel> kernel;
  Ref<Allocation> out;
  std::vector<Ref<Allocation>> in;
  std::vector<Global> globals;
};
struct Closures : Object {
  static constexpr Is kIs = Is::kClosures;
  Closures() : Object(kIs) {}
  std::vector<Ref<Closure>> all;
};

// ---- contexts ----

enum { kMessageError = 3, kMessageUser = 4 };         // RenderScript.RS_MESSAGE_TO_CLIENT_*
enum { kErrorBadScript = 1, kErrorBadValue = 3 };  // RS_ERROR_*: not fatal ones

struct Context {
  struct Held {
    Ref<Object> object;
    int times;  // each id given to Java is given back once
  };
  struct Message {
    int type, id;
    std::string bytes;
  };

  jlong Give(const Ref<Object>& o) {
    if (o == nullptr) return 0;
    std::lock_guard<std::mutex> lock(mutex);
    const jlong id = reinterpret_cast<jlong>(o.get());
    auto& held = objects[id];
    held.object = o;
    held.times++;
    return id;
  }
  template <class T>
  Ref<T> Get(jlong id) {
    std::lock_guard<std::mutex> lock(mutex);
    auto it = objects.find(id);
    if (it == objects.end() || it->second.object->is != T::kIs) return nullptr;
    return std::static_pointer_cast<T>(it->second.object);
  }
  void Drop(jlong id) {
    Ref<Object> last;  // (goes after the lock)
    std::lock_guard<std::mutex> lock(mutex);
    auto it = objects.find(id);
    if (it == objects.end() || --it->second.times > 0) return;
    last = std::move(it->second.object);
    objects.erase(it);
  }
  void Send(int type, int id, std::string bytes) {
    std::lock_guard<std::mutex> lock(mutex);
    messages.push_back({type, id, std::move(bytes)});
    news.notify_all();
  }

  std::mutex mutex;
  std::condition_variable news;
  std::unordered_map<jlong, Held> objects;
  std::deque<Message> messages;
  bool closed = false;
};

Context& Of(jlong con) { return *reinterpret_cast<Context*>(con); }

template <class T>
Ref<T> Get(jlong con, jlong id) {
  return Of(con).Get<T>(id);
}

std::string String(JNIEnv* env, jstring s) {
  if (s == nullptr) return "";
  const char* p = env->GetStringUTFChars(s, nullptr);
  std::string r(p);
  env->ReleaseStringUTFChars(s, p);
  return r;
}
std::vector<jlong> Longs(JNIEnv* env, jlongArray a) {
  std::vector<jlong> v(a == nullptr ? 0 : env->GetArrayLength(a));
  if (!v.empty()) env->GetLongArrayRegion(a, 0, static_cast<jsize>(v.size()), v.data());
  return v;
}
std::vector<jint> Ints(JNIEnv* env, jintArray a) {
  std::vector<jint> v(a == nullptr ? 0 : env->GetArrayLength(a));
  if (!v.empty()) env->GetIntArrayRegion(a, 0, static_cast<jsize>(v.size()), v.data());
  return v;
}

jint system_pointer_size(JNIEnv*, jclass) { return sizeof(void*); }
jlong device_create(JNIEnv*, jobject) { return 1; }
jlong context_create(JNIEnv*, jobject, jlong, jint, jint, jint) { return reinterpret_cast<jlong>(new Context); }
void context_destroy(JNIEnv*, jobject, jlong con) { delete &Of(con); }  // its message thread has ended by now
void context_deinit_client(JNIEnv*, jobject, jlong con) {
  std::lock_guard<std::mutex> lock(Of(con).mutex);
  Of(con).closed = true;
  Of(con).news.notify_all();
}
/// Waits for a message: its type, and in `about` its id and size. 0: the context is being closed.
jint context_peek(JNIEnv* env, jobject, jlong con, jintArray about) {
  Context& c = Of(con);
  std::unique_lock<std::mutex> lock(c.mutex);
  c.news.wait(lock, [&] { return c.closed || !c.messages.empty(); });
  if (c.messages.empty()) return 0;
  const auto& m = c.messages.front();
  const jint told[2] = {m.id, static_cast<jint>(m.bytes.size())};
  env->SetIntArrayRegion(about, 0, 2, told);
  return m.type;
}
Context::Message Take(jlong con) {
  Context& c = Of(con);
  std::lock_guard<std::mutex> lock(c.mutex);
  if (c.messages.empty()) return {};
  Context::Message m = std::move(c.messages.front());
  c.messages.pop_front();
  return m;
}
jint context_user_message(JNIEnv* env, jobject, jlong con, jintArray data) {
  Context::Message m = Take(con);
  const jsize n = std::min<jsize>(env->GetArrayLength(data), static_cast<jsize>(m.bytes.size() / 4));
  env->SetIntArrayRegion(data, 0, n, reinterpret_cast<const jint*>(m.bytes.data()));
  return m.type;
}
jstring context_error_message(JNIEnv* env, jobject, jlong con) { return env->NewStringUTF(Take(con).bytes.c_str()); }
void context_send(JNIEnv* env, jobject, jlong con, jint id, jintArray data) {
  std::vector<jint> v = Ints(env, data);
  Of(con).Send(kMessageUser, id, std::string(reinterpret_cast<const char*>(v.data()), v.size() * 4));
}

void object_drop(JNIEnv*, jobject, jlong con, jlong id) { Of(con).Drop(id); }
void object_set_name(JNIEnv* env, jobject, jlong con, jlong id, jbyteArray name) {
  std::string s(env->GetArrayLength(name), '\0');
  env->GetByteArrayRegion(name, 0, static_cast<jsize>(s.size()), reinterpret_cast<jbyte*>(&s[0]));
  Context& c = Of(con);
  std::lock_guard<std::mutex> lock(c.mutex);
  auto it = c.objects.find(id);
  if (it != c.objects.end()) it->second.object->name = s;
}
jstring object_name(JNIEnv* env, jobject, jlong con, jlong id) {
  Context& c = Of(con);
  std::lock_guard<std::mutex> lock(c.mutex);
  auto it = c.objects.find(id);
  return it == c.objects.end() || it->second.object->name.empty() ? nullptr
                                                                  : env->NewStringUTF(it->second.object->name.c_str());
}

// ---- elements, types ----

jlong element_create(JNIEnv*, jobject, jlong con, jlong type, jint kind, jboolean normalized, jint n) {
  auto e = std::make_shared<Element>();
  e->type = static_cast<int>(type), e->kind = kind, e->n = n, e->normalized = normalized;
  const bool packed = type >= 13 && type <= 15;  // 565 and the like
  e->bytes = BytesOf(e->type) * (packed ? 1 : n == 3 ? 4 : n);
  return e->bytes == 0 ? 0 : Of(con).Give(e);
}
jlong element_create_struct(JNIEnv* env, jobject, jlong con, jlongArray elements, jobjectArray names, jintArray counts) {
  const auto ids = Longs(env, elements);
  const auto times = Ints(env, counts);
  auto e = std::make_shared<Element>();
  for (size_t i = 0; i < ids.size(); i++) {
    auto part = Get<Element>(con, ids[i]);
    if (part == nullptr || i >= times.size()) return 0;
    auto name = static_cast<jstring>(env->GetObjectArrayElement(names, static_cast<jsize>(i)));
    e->fields.push_back({part, String(env, name), times[i], e->bytes});
    env->DeleteLocalRef(name);
    e->bytes += part->bytes * times[i];
  }
  return Of(con).Give(e);
}
void element_data(JNIEnv* env, jobject, jlong con, jlong id, jintArray data) {
  auto e = Get<Element>(con, id);
  if (e == nullptr || env->GetArrayLength(data) < 5) return;
  const jint v[5] = {e->type, e->kind, e->normalized, e->n, static_cast<jint>(e->fields.size())};
  env->SetIntArrayRegion(data, 0, 5, v);
}
void element_parts(JNIEnv* env, jobject, jlong con, jlong id, jlongArray ids, jobjectArray names, jintArray counts) {
  auto e = Get<Element>(con, id);
  if (e == nullptr) return;
  for (jsize i = 0; i < std::min<jsize>(env->GetArrayLength(ids), static_cast<jsize>(e->fields.size())); i++) {
    const jlong part = Of(con).Give(e->fields[i].element);
    env->SetLongArrayRegion(ids, i, 1, &part);
    jstring name = env->NewStringUTF(e->fields[i].name.c_str());
    env->SetObjectArrayElement(names, i, name);
    env->DeleteLocalRef(name);
    env->SetIntArrayRegion(counts, i, 1, &e->fields[i].count);
  }
}

jlong type_create(JNIEnv*, jobject, jlong con, jlong element, jint x, jint y, jint z, jboolean mipmaps, jboolean faces,
                  jint yuv) {
  auto t = std::make_shared<Type>();
  t->element = Get<Element>(con, element);
  if (t->element == nullptr || x < 1 || y < 0 || z < 0) return 0;
  t->x = x, t->y = y, t->z = z, t->mipmaps = mipmaps, t->faces = faces, t->yuv = yuv;
  return Of(con).Give(t);
}
void type_data(JNIEnv* env, jobject, jlong con, jlong id, jlongArray data) {
  auto t = Get<Type>(con, id);
  if (t == nullptr || env->GetArrayLength(data) < 6) return;
  const jlong v[6] = {t->x, t->y, t->z, t->mipmaps, t->faces, Of(con).Give(t->element)};
  env->SetLongArrayRegion(data, 0, 6, v);
}

// ---- allocations ----

/// Half the size, each cell from the up to eight of the level above it.
template <class T>
void Halve(const Allocation& a, int face, int level, int n) {
  const auto &from = a.levels[level - 1], &to = a.levels[level];
  for (int z = 0; z < to.z; z++) {
    for (int y = 0; y < to.y; y++) {
      T* o = reinterpret_cast<T*>(a.at(level, face, 0, y, z));
      for (int x = 0; x < to.x * n; x++) {
        float sum = 0;
        for (int i = 0; i < 8; i++) {
          sum += reinterpret_cast<const T*>(a.at(level - 1, face, std::min(x / n * 2 + (i & 1), from.x - 1),
                                                 std::min(y * 2 + (i >> 1 & 1), from.y - 1),
                                                 std::min(z * 2 + (i >> 2), from.z - 1)))[x % n];
        }
        o[x] = static_cast<T>(sum / 8 + (sizeof(T) == 1 ? 0.5f : 0));
      }
    }
  }
}
void Mipmaps(const Allocation& a) {
  const Element& e = *a.type->element;
  if (!a.type->mipmaps || (e.type != kUnsigned8 && e.type != kFloat32)) return;
  const int n = e.n == 3 ? 4 : e.n;
  for (int face = 0; face < (a.type->faces ? 6 : 1); face++) {
    for (int level = 1; level < static_cast<int>(a.levels.size()); level++) {
      e.type == kFloat32 ? Halve<float>(a, face, level, n) : Halve<uint8_t>(a, face, level, n);
    }
  }
}

jlong allocation_create(JNIEnv*, jobject, jlong con, jlong type, jint, jint, jlong) {
  auto t = Get<Type>(con, type);
  auto a = std::make_shared<Allocation>();
  return t == nullptr || !a->Create(t) ? 0 : Of(con).Give(a);
}

/// Rows of a bitmap that has the allocation's format, which Java has made sure of.
bool MoveBitmap(JNIEnv* env, Allocation& a, jobject jbitmap, bool to_bitmap) {
  ABitmap* b = jbitmap == nullptr ? nullptr : ABitmap_acquireBitmapFromJava(env, jbitmap);
  if (b == nullptr) return false;
  const AndroidBitmapInfo info = ABitmap_getInfo(b);
  auto* pixels = static_cast<uint8_t*>(ABitmap_getPixels(b));
  if (pixels != nullptr && pixels != a.data) {
    const auto& l = a.levels[0];
    const size_t bytes = std::min<size_t>(info.stride, l.x * a.type->element->bytes);
    for (int y = 0; y < std::min(l.y, static_cast<int>(info.height)); y++) {
      uint8_t* theirs = pixels + static_cast<size_t>(y) * info.stride;
      to_bitmap ? memcpy(theirs, a.at(0, 0, 0, y), bytes) : memcpy(a.at(0, 0, 0, y), theirs, bytes);
    }
  }
  if (to_bitmap) ABitmap_notifyPixelsChanged(b);
  else a.Changed();
  ABitmap_releaseRef(b);
  return pixels != nullptr;
}
jlong allocation_of_bitmap(JNIEnv* env, jobject, jlong con, jlong type, jint, jobject bitmap, jint) {
  auto t = Get<Type>(con, type);
  auto a = std::make_shared<Allocation>();
  if (t == nullptr || !a->Create(t) || !MoveBitmap(env, *a, bitmap, false)) return 0;
  Mipmaps(*a);
  return Of(con).Give(a);
}
jlong allocation_in_bitmap(JNIEnv* env, jobject, jlong con, jlong type, jint, jobject bitmap, jint) {
  auto t = Get<Type>(con, type);
  ABitmap* b = t == nullptr || bitmap == nullptr ? nullptr : ABitmap_acquireBitmapFromJava(env, bitmap);
  auto a = std::make_shared<Allocation>();
  return b == nullptr || !a->Create(t, b) ? 0 : Of(con).Give(a);
}
void allocation_from_bitmap(JNIEnv* env, jobject, jlong con, jlong id, jobject bitmap) {
  if (auto a = Get<Allocation>(con, id)) MoveBitmap(env, *a, bitmap, false);
}
void allocation_to_bitmap(JNIEnv* env, jobject, jlong con, jlong id, jobject bitmap) {
  if (auto a = Get<Allocation>(con, id)) MoveBitmap(env, *a, bitmap, true);
}
jlong allocation_type(JNIEnv*, jobject, jlong con, jlong id) {
  auto a = Get<Allocation>(con, id);
  return a == nullptr ? 0 : Of(con).Give(a->type);
}

struct Region {
  int level, face, x, y, z, w, h, d;
  bool in(const Allocation& a) const {
    if (level < 0 || level >= static_cast<int>(a.levels.size()) || face < 0 || face >= (a.type->faces ? 6 : 1)) return false;
    const auto& l = a.levels[level];
    return x >= 0 && y >= 0 && z >= 0 && w >= 0 && h >= 0 && d >= 0 && w <= l.x - x && h <= l.y - y && d <= l.z - z;
  }
};

/// Cells between an allocation and the app's memory, which has them without gaps between the rows; with
/// `tight`, those of three components also without the room for a fourth.
void Move(Allocation& a, const Region& r, uint8_t* app, size_t app_bytes, bool read, bool tight) {
  const size_t cell = a.type->element->bytes, theirs = tight ? cell / 4 * 3 : cell, line = theirs * r.w;
  if (!r.in(a) || line * r.h * r.d > app_bytes) return;
  auto copy = [&](uint8_t* ours, size_t n) {
    read ? memcpy(app, ours, n) : memcpy(ours, app, n);
    app += n;
    app_bytes -= n;
  };
  for (int z = r.z; z < r.z + r.d; z++) {
    for (int y = r.y; y < r.y + r.h; y++) {
      uint8_t* ours = a.at(r.level, r.face, r.x, y, z);
      if (!tight) copy(ours, line);
      else for (int x = 0; x < r.w; x++) copy(ours + x * cell, theirs);
    }
  }
  if (a.type->yuv == 0 || r.level != 0) return;
  // The colors come behind: V and then U, or by turns.
  const bool planar = a.chroma_step == 1;
  for (int plane = 2; plane >= (planar ? 1 : 2); plane--) {
    const auto& l = a.levels[plane];
    const size_t n = planar ? (r.w + 1) / 2 : (r.w + 1) / 2 * 2;
    for (int y = r.y / 2; y < (r.y + r.h + 1) / 2 && n <= app_bytes; y++) {
      copy(a.data + l.at + y * l.stride + r.x / 2 * a.chroma_step, n);
    }
  }
}
/// The same with a Java array of elements of `type`.
void MoveArray(JNIEnv* env, jlong con, jlong id, const Region& r, jobject array, int type, bool read, bool tight) {
  auto a = Get<Allocation>(con, id);
  if (a == nullptr || array == nullptr) return;
  auto j = static_cast<jarray>(array);
  const size_t bytes = env->GetArrayLength(j) * BytesOf(type);
  if (void* p = env->GetPrimitiveArrayCritical(j, nullptr)) {
    Move(*a, r, static_cast<uint8_t*>(p), bytes, read, tight);
    env->ReleasePrimitiveArrayCritical(j, p, read ? 0 : JNI_ABORT);
  }
  if (!read) a->Changed();
}

void allocation_write1(JNIEnv* env, jobject, jlong con, jlong id, jint x, jint level, jint n, jobject array, jint,
                       jint type, jint, jboolean tight) {
  MoveArray(env, con, id, {level, 0, x, 0, 0, n, 1, 1}, array, type, false, tight);
}
void allocation_write2(JNIEnv* env, jobject, jlong con, jlong id, jint x, jint y, jint level, jint face, jint w, jint h,
                       jobject array, jint, jint type, jint, jboolean tight) {
  MoveArray(env, con, id, {level, face, x, y, 0, w, h, 1}, array, type, false, tight);
}
void allocation_write3(JNIEnv* env, jobject, jlong con, jlong id, jint x, jint y, jint z, jint level, jint w, jint h,
                       jint d, jobject array, jint, jint type, jint, jboolean tight) {
  MoveArray(env, con, id, {level, 0, x, y, z, w, h, d}, array, type, false, tight);
}
void allocation_read1(JNIEnv* env, jobject, jlong con, jlong id, jint x, jint level, jint n, jobject array, jint,
                      jint type, jint, jboolean tight) {
  MoveArray(env, con, id, {level, 0, x, 0, 0, n, 1, 1}, array, type, true, tight);
}
void allocation_read2(JNIEnv* env, jobject, jlong con, jlong id, jint x, jint y, jint level, jint face, jint w, jint h,
                      jobject array, jint, jint type, jint, jboolean tight) {
  MoveArray(env, con, id, {level, face, x, y, 0, w, h, 1}, array, type, true, tight);
}
void allocation_read3(JNIEnv* env, jobject, jlong con, jlong id, jint x, jint y, jint z, jint level, jint w, jint h,
                      jint d, jobject array, jint, jint type, jint, jboolean tight) {
  MoveArray(env, con, id, {level, 0, x, y, z, w, h, d}, array, type, true, tight);
}
void allocation_read(JNIEnv* env, jobject, jlong con, jlong id, jobject array, jint type, jint, jboolean tight) {
  auto a = Get<Allocation>(con, id);
  if (a == nullptr) return;
  const auto& l = a->levels[0];
  MoveArray(env, con, id, {0, 0, 0, 0, 0, l.x, l.y, l.z}, array, type, true, tight);
}

/// From one allocation to another, of the same element.
void Copy(jlong con, jlong to_id, Region to, jlong from_id, Region from) {
  auto a = Get<Allocation>(con, to_id), b = Get<Allocation>(con, from_id);
  if (a == nullptr || b == nullptr || !to.in(*a) || !from.in(*b) || a->type->element->bytes != b->type->element->bytes) return;
  for (int z = 0; z < to.d; z++) {
    for (int y = 0; y < to.h; y++) {
      memmove(a->at(to.level, to.face, to.x, to.y + y, to.z + z), b->at(from.level, from.face, from.x, from.y + y, from.z + z),
              to.w * a->type->element->bytes);
    }
  }
  a->Changed();
}
void allocation_copy2(JNIEnv*, jobject, jlong con, jlong to, jint x, jint y, jint level, jint face, jint w, jint h,
                      jlong from, jint fx, jint fy, jint flevel, jint fface) {
  Copy(con, to, {level, face, x, y, 0, w, h, 1}, from, {flevel, fface, fx, fy, 0, w, h, 1});
}
void allocation_copy3(JNIEnv*, jobject, jlong con, jlong to, jint x, jint y, jint z, jint level, jint w, jint h, jint d,
                      jlong from, jint fx, jint fy, jint fz, jint flevel) {
  Copy(con, to, {level, 0, x, y, z, w, h, d}, from, {flevel, 0, fx, fy, fz, w, h, d});
}

/// One component of one cell (a field of a structure).
void MovePart(JNIEnv* env, jlong con, jlong id, const Region& r, int part, jbyteArray data, int bytes, bool read) {
  auto a = Get<Allocation>(con, id);
  if (a == nullptr || !r.in(*a)) return;
  const Element& e = *a->type->element;
  size_t at, size;
  if (!e.fields.empty()) {
    if (part < 0 || part >= static_cast<int>(e.fields.size())) return;
    at = e.fields[part].at, size = e.fields[part].element->bytes * e.fields[part].count;
  } else {
    if (part < 0 || part >= e.n) return;
    size = BytesOf(e.type), at = part * size;
  }
  const jsize n = std::min<jsize>({static_cast<jsize>(size), bytes, env->GetArrayLength(data)});
  auto* p = reinterpret_cast<jbyte*>(a->at(r.level, 0, r.x, r.y, r.z) + at);
  read ? env->SetByteArrayRegion(data, 0, n, p) : env->GetByteArrayRegion(data, 0, n, p);
  if (!read) a->Changed();
}
void allocation_write_part(JNIEnv* env, jobject, jlong con, jlong id, jint x, jint y, jint z, jint level, jint part,
                           jbyteArray data, jint bytes) {
  MovePart(env, con, id, {level, 0, x, y, z, 1, 1, 1}, part, data, bytes, false);
}
void allocation_read_part(JNIEnv* env, jobject, jlong con, jlong id, jint x, jint y, jint z, jint level, jint part,
                          jbyteArray data, jint bytes) {
  MovePart(env, con, id, {level, 0, x, y, z, 1, 1, 1}, part, data, bytes, true);
}

jobject allocation_buffer(JNIEnv* env, jobject, jlong con, jlong id, jlongArray stride, jint, jint y, jint z) {
  auto a = Get<Allocation>(con, id);
  if (a == nullptr) return nullptr;
  const jlong s = static_cast<jlong>(a->levels[0].stride);
  env->SetLongArrayRegion(stride, 0, 1, &s);
  return env->NewDirectByteBuffer(a->data, s * std::max(1, y) * std::max(1, z));
}
void allocation_sync(JNIEnv*, jobject, jlong con, jlong id, jint) {
  if (auto a = Get<Allocation>(con, id)) a->Changed();
}
void allocation_mipmaps(JNIEnv*, jobject, jlong con, jlong id) {
  if (auto a = Get<Allocation>(con, id)) Mipmaps(*a);
}

// USAGE_IO_OUTPUT: ioSend() shows the pixels in a Surface.
void allocation_set_surface(JNIEnv* env, jobject, jlong con, jlong id, jobject surface) {
  auto a = Get<Allocation>(con, id);
  if (a == nullptr) return;
  if (a->window != nullptr) ANativeWindow_release(a->window);
  a->window = surface == nullptr ? nullptr : ANativeWindow_fromSurface(env, surface);
  if (a->window != nullptr) {
    ANativeWindow_setBuffersGeometry(a->window, a->levels[0].x, a->levels[0].y, WINDOW_FORMAT_RGBA_8888);
  }
}
void allocation_send(JNIEnv*, jobject, jlong con, jlong id) {
  auto a = Get<Allocation>(con, id);
  ANativeWindow_Buffer b;
  if (a == nullptr || a->window == nullptr || a->type->element->bytes != 4 || ANativeWindow_lock(a->window, &b, nullptr) != 0) return;
  const auto& l = a->levels[0];
  for (int y = 0; y < std::min(l.y, b.height); y++) {
    memcpy(static_cast<uint8_t*>(b.bits) + static_cast<size_t>(y) * b.stride * 4, a->at(0, 0, 0, y), std::min(l.x, b.stride) * 4);
  }
  ANativeWindow_unlockAndPost(a->window);
}
jobject allocation_surface(JNIEnv*, jobject, jlong, jlong) {
  ALOGW("RenderScript: an allocation that takes frames from a Surface isn't supported");
  return nullptr;
}

// ---- kernels ----

bool AsImage(const Ref<Allocation>& a, Image* m) {
  if (a == nullptr) return false;
  const Element& e = *a->type->element;
  if (e.type != kUnsigned8 && e.type != kFloat32) return false;
  const auto& l = a->levels[0];
  *m = {a->data, l.stride, l.plane, l.x, l.y, l.z, e.type == kFloat32, e.n};
  return true;
}

/// What went wrong, or null.
const char* Run(const Script& s, int slot, const Ref<Allocation>& from, const Ref<Allocation>& to, const std::vector<jint>& limits) {
  // Where the input is: some kernels are called with it, others have it in a variable.
  const int variable = s.intrinsic == kYuvToRgb || s.intrinsic == kResize ? 0 : 1;
  const bool around = s.intrinsic == kBlur || s.intrinsic == kConvolve3x3 || s.intrinsic == kConvolve5x5 || s.intrinsic == kResize;
  auto object = [&](int i) {
    auto it = s.objects.find(i);
    return it == s.objects.end() ? nullptr : it->second;
  };
  const Ref<Allocation> source = around || s.intrinsic == kYuvToRgb ? object(variable) : from;
  Image in, out;
  if (!AsImage(source, &in)) return "no input, or one of a type the kernel can't take";
  if (s.intrinsic == kHistogram) out = in;
  else if (!AsImage(to, &out)) return "no output, or one of a type the kernel can't take";

  Range r = {0, out.x, 0, out.y, 0, out.z};
  if (limits.size() >= 6) {
    int* range[] = {&r.x0, &r.x1, &r.y0, &r.y1, &r.z0, &r.z1};
    for (int i = 0; i < 6; i += 2) {
      if (limits[i + 1] <= 0) continue;
      *range[i + 1] = std::min(*range[i + 1], limits[i + 1]);
      *range[i] = std::clamp(limits[i], 0, *range[i + 1]);
    }
  }
  if (s.intrinsic != kResize && s.intrinsic != kYuvToRgb) {
    r.x1 = std::min(r.x1, in.x), r.y1 = std::min(r.y1, in.y), r.z1 = std::min(r.z1, in.z);
  }
  if (r.x0 >= r.x1 || r.y0 >= r.y1 || r.z0 >= r.z1) return nullptr;

  std::vector<uint8_t> copy;
  if (around) {
    if (in.floats != out.floats || in.n != out.n) return "input and output are of different types";
    if (in.data == out.data) {  // it reads pixels it has already written
      copy.assign(in.data, in.data + in.stride * in.y);
      in.data = copy.data();
    }
  }
  auto colors = [](const Image& m) { return !m.floats && m.n == 4; };
  switch (s.intrinsic) {
    case kConvolve3x3: Convolve(in, out, r, s.floats(0), 3); break;
    case kConvolve5x5: Convolve(in, out, r, s.floats(0), 5); break;
    case kBlur: Blur(in, out, r, std::clamp(s.floats(0)[0], 0.f, 25.f)); break;
    case kColorMatrix: ColorMatrix(in, out, r, s.floats(0), s.floats(1)); break;
    case kLut: {
      auto tables = object(0);
      if (!colors(in) || !colors(out) || tables == nullptr || tables->face_bytes < 1024) return "it takes colors, and a table";
      Lut(in, out, r, tables->data);
      break;
    }
    case k3dLut: {
      Image cube;
      if (!colors(in) || !colors(out) || !AsImage(object(0), &cube) || !colors(cube)) return "it takes colors, and a cube of them";
      Lut3d(in, out, r, cube);
      break;
    }
    case kBlend:
      if (!colors(in) || !colors(out)) return "it takes colors";
      if (!Blend(in, out, r, slot)) return "there is no such way to blend";
      break;
    case kYuvToRgb: {
      if (!colors(out) || in.floats) return "it takes bytes and makes colors";
      const Allocation& a = *source;
      if (a.type->yuv != 0) {
        r.x1 = std::min(r.x1, in.x), r.y1 = std::min(r.y1, in.y);
        YuvToRgb(a.data, in.stride, a.data + a.levels[1].at, a.data + a.levels[2].at, a.levels[1].stride, a.chroma_step, out, r);
        break;
      }
      // NV21 in plain bytes: in one row, or in rows as wide as the picture.
      const size_t stride = a.type->y == 0 ? out.x : in.stride, luma = stride * out.y;
      const size_t last = luma + (out.y - 1) / 2 * stride + (out.x - 1) / 2 * 2 + 1;
      if (last >= std::max(a.face_bytes, in.stride * in.y)) return "the input is smaller than the picture";
      YuvToRgb(a.data, stride, a.data + luma + 1, a.data + luma, stride, 2, out, r);
      break;
    }
    case kHistogram: {
      auto counts = object(1);
      if (in.floats || counts == nullptr) return "it takes bytes, and needs an output";
      const Element& e = *counts->type->element;
      const int columns = slot == 1 ? 1 : e.n;
      if (BytesOf(e.type) != 4 || counts->type->x < 256 || columns > in.n || (slot == 1 && e.n != 1)) return "the output doesn't fit";
      Histogram(in, r, reinterpret_cast<uint32_t*>(counts->data), columns, slot == 1 ? s.floats(0) : nullptr);
      break;
    }
    case kResize: Resize(in, out, r); break;
    default: return "there is no such kernel";
  }
  if (to != nullptr) to->Changed();
  return nullptr;
}
void RunAndTell(jlong con, const Script& s, int slot, const Ref<Allocation>& from, const Ref<Allocation>& to,
                const std::vector<jint>& limits = {}) {
  if (const char* wrong = Run(s, slot, from, to, limits)) {
    Of(con).Send(kMessageError, kErrorBadValue, "intrinsic " + std::to_string(s.intrinsic) + ": " + wrong);
  }
}

jlong script_create_own(JNIEnv* env, jobject, jlong, jstring name, jstring, jbyteArray, jint) {
  ALOGE("RenderScript: the app's script %s is LLVM bitcode, which can't be compiled on iOS", String(env, name).c_str());
  return 0;
}
jlong script_create(JNIEnv*, jobject, jlong con, jint intrinsic, jlong) {
  auto s = std::make_shared<Script>();
  s->intrinsic = intrinsic;
  auto value = [&](int slot, std::vector<float> v) {
    s->values[slot].resize(v.size() * 4);
    s->set(slot, v.data(), v.size() * 4);
  };
  switch (intrinsic) {
    case kConvolve3x3: value(0, {0, 0, 0, 0, 1, 0, 0, 0, 0}); break;
    case kConvolve5x5: value(0, std::vector<float>(25, 1 / 25.f)); break;
    case kBlur: value(0, {5}); break;
    case kColorMatrix:
      value(0, {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1});
      value(1, {0, 0, 0, 0});
      break;
    case kHistogram: value(0, {0.299f, 0.587f, 0.114f, 0}); break;
    case kLut: case k3dLut: case kYuvToRgb: case kBlend: case kResize: break;
    default:
      ALOGE("RenderScript: there is no intrinsic %d", intrinsic);
      return 0;
  }
  return Of(con).Give(s);
}
template <class T>
void script_set(JNIEnv*, jobject, jlong con, jlong id, jint slot, T value) {
  if (auto s = Get<Script>(con, id)) s->set(slot, &value, sizeof value);
}
void script_set_bytes(JNIEnv* env, jobject, jlong con, jlong id, jint slot, jbyteArray data) {
  auto s = Get<Script>(con, id);
  if (s == nullptr) return;
  std::vector<jbyte> v(env->GetArrayLength(data));
  env->GetByteArrayRegion(data, 0, static_cast<jsize>(v.size()), v.data());
  s->set(slot, v.data(), v.size());
}
void script_set_object(JNIEnv*, jobject, jlong con, jlong id, jint slot, jlong object) {
  if (auto s = Get<Script>(con, id)) s->objects[slot] = Get<Allocation>(con, object);
}
void script_for_each(JNIEnv* env, jobject, jlong con, jlong id, jint slot, jlongArray in, jlong out, jbyteArray, jintArray limits) {
  auto s = Get<Script>(con, id);
  if (s == nullptr) return;
  const auto ins = Longs(env, in);
  RunAndTell(con, *s, slot, ins.empty() ? nullptr : Get<Allocation>(con, ins[0]), Get<Allocation>(con, out), Ints(env, limits));
}
jlong script_kernel(JNIEnv*, jobject, jlong con, jlong script, jint slot, jint) {
  auto k = std::make_shared<Kernel>();
  k->script = Get<Script>(con, script);
  k->slot = slot;
  return k->script == nullptr ? 0 : Of(con).Give(k);
}
jlong script_field(JNIEnv*, jobject, jlong con, jlong script, jint slot) {
  auto f = std::make_shared<Field>();
  f->script = Get<Script>(con, script);
  f->slot = slot;
  return f->script == nullptr ? 0 : Of(con).Give(f);
}

// ---- groups ----

jlong group_create(JNIEnv* env, jobject, jlong con, jlongArray kernels, jlongArray from, jlongArray to, jlongArray fields,
                   jlongArray types) {
  auto g = std::make_shared<Group>();
  const auto ks = Longs(env, kernels), fs = Longs(env, from), ts = Longs(env, to), vs = Longs(env, fields), ms = Longs(env, types);
  for (size_t i = 0; i < fs.size(); i++) {
    Group::Link link = {Get<Kernel>(con, fs[i]), Get<Kernel>(con, ts[i]), Get<Field>(con, vs[i]), nullptr};
    for (const auto& l : g->links) {
      if (l.from == link.from) link.memory = l.memory;
    }
    auto type = Get<Type>(con, ms[i]);
    if (link.from == nullptr || (link.to == nullptr && link.field == nullptr) || type == nullptr) return 0;
    if (link.memory == nullptr) {
      link.memory = std::make_shared<Allocation>();
      if (!link.memory->Create(type)) return 0;
    }
    g->links.push_back(link);
  }
  std::vector<Ref<Kernel>> left;
  for (jlong k : ks) {
    if (auto kernel = Get<Kernel>(con, k)) left.push_back(kernel);
  }
  while (!left.empty()) {
    auto ready = std::find_if(left.begin(), left.end(), [&](const Ref<Kernel>& k) {
      return std::none_of(g->links.begin(), g->links.end(), [&](const Group::Link& l) {
        const bool takes = l.to != nullptr ? l.to == k : l.field->script == k->script;
        return takes && l.from != k && std::find(left.begin(), left.end(), l.from) != left.end();
      });
    });
    if (ready == left.end()) return 0;  // in a circle
    g->kernels.push_back(*ready);
    left.erase(ready);
  }
  return Of(con).Give(g);
}
void group_set_in(JNIEnv*, jobject, jlong con, jlong id, jlong kernel, jlong allocation) {
  if (auto g = Get<Group>(con, id)) g->in[Get<Kernel>(con, kernel).get()] = Get<Allocation>(con, allocation);
}
void group_set_out(JNIEnv*, jobject, jlong con, jlong id, jlong kernel, jlong allocation) {
  if (auto g = Get<Group>(con, id)) g->out[Get<Kernel>(con, kernel).get()] = Get<Allocation>(con, allocation);
}
void group_run(JNIEnv*, jobject, jlong con, jlong id) {
  auto g = Get<Group>(con, id);
  if (g == nullptr) return;
  for (const auto& k : g->kernels) {
    auto given = [&](const std::map<Kernel*, Ref<Allocation>>& m) {
      auto it = m.find(k.get());
      return it == m.end() ? nullptr : it->second;
    };
    Ref<Allocation> in = given(g->in), out = given(g->out);
    for (const auto& l : g->links) {
      if (l.to == k) in = l.memory;
      if (l.field != nullptr && l.field->script == k->script) k->script->objects[l.field->slot] = l.memory;
      if (l.from == k && out == nullptr) out = l.memory;
    }
    RunAndTell(con, *k->script, k->slot, in, out);
  }
}

jlong closure_create(JNIEnv* env, jobject, jlong con, jlong kernel, jlong out, jlongArray fields, jlongArray values,
                     jintArray sizes, jlongArray, jlongArray) {
  auto c = std::make_shared<Closure>();
  c->kernel = Get<Kernel>(con, kernel);
  c->out = Get<Allocation>(con, out);
  if (c->kernel == nullptr) return 0;
  const auto fs = Longs(env, fields), vs = Longs(env, values);
  const auto ns = Ints(env, sizes);
  for (size_t i = 0; i < fs.size(); i++) {
    // The arguments come first, without a field. (What is bound later is still 0.)
    auto object = Get<Allocation>(con, vs[i]);
    if (fs[i] == 0) c->in.push_back(object);
    else c->globals.push_back({Get<Field>(con, fs[i]), object, vs[i], ns[i]});
  }
  return Of(con).Give(c);
}
void closure_set_argument(JNIEnv*, jobject, jlong con, jlong id, jint index, jlong value, jint) {
  auto c = Get<Closure>(con, id);
  if (c != nullptr && index >= 0 && index < static_cast<int>(c->in.size())) c->in[index] = Get<Allocation>(con, value);
}
void closure_set_global(JNIEnv*, jobject, jlong con, jlong id, jlong field, jlong value, jint size) {
  auto c = Get<Closure>(con, id);
  auto f = Get<Field>(con, field);
  if (c == nullptr) return;
  for (auto& g : c->globals) {
    if (g.field == f) g.object = Get<Allocation>(con, value), g.value = value, g.bytes = size;
  }
}
jlong closures_create(JNIEnv* env, jobject, jlong con, jstring name, jstring, jlongArray closures) {
  auto g = std::make_shared<Closures>();
  g->name = String(env, name);
  for (jlong id : Longs(env, closures)) {
    if (auto c = Get<Closure>(con, id)) g->all.push_back(c);
  }
  return Of(con).Give(g);
}
void closures_run(JNIEnv*, jobject, jlong con, jlong id) {
  auto g = Get<Closures>(con, id);
  if (g == nullptr) return;
  for (const auto& c : g->all) {
    for (const auto& v : c->globals) {
      if (v.field == nullptr) continue;
      if (v.bytes > 0) v.field->script->set(v.field->slot, &v.value, v.bytes);
      else v.field->script->objects[v.field->slot] = v.object;
    }
    RunAndTell(con, *c->kernel->script, c->kernel->slot, c->in.empty() ? nullptr : c->in[0], c->out);
  }
}

jlong sampler_create(JNIEnv*, jobject, jlong con, jint, jint, jint, jint, jint, jfloat) {
  return Of(con).Give(std::make_shared<Object>(Is::kSampler));  // only an app's own scripts look at one
}

#define M(name, sig, fn) {name, sig, reinterpret_cast<void*>(fn)}
#define BITMAP "Landroid/graphics/Bitmap;"
#define OBJECT "Ljava/lang/Object;"
#define STRING "Ljava/lang/String;"
const JNINativeMethod kMethods[] = {
    M("rsnSystemGetPointerSize", "()I", system_pointer_size),
    M("nDeviceCreate", "()J", device_create),
    M("rsnContextCreate", "(JIII)J", context_create),
    M("rsnContextDestroy", "(J)V", context_destroy),
    M("nContextDeinitToClient", "(J)V", context_deinit_client),
    M("nContextPeekMessage", "(J[I)I", context_peek),
    M("nContextGetUserMessage", "(J[I)I", context_user_message),
    M("nContextGetErrorMessage", "(J)" STRING, context_error_message),
    M("rsnContextSendMessage", "(JI[I)V", context_send),
    M("rsnObjDestroy", "(JJ)V", object_drop),
    M("rsnAssignName", "(JJ[B)V", object_set_name),
    M("rsnGetName", "(JJ)" STRING, object_name),
    M("rsnElementCreate", "(JJIZI)J", element_create),
    M("rsnElementCreate2", "(J[J[" STRING "[I)J", element_create_struct),
    M("rsnElementGetNativeData", "(JJ[I)V", element_data),
    M("rsnElementGetSubElements", "(JJ[J[" STRING "[I)V", element_parts),
    M("rsnTypeCreate", "(JJIIIZZI)J", type_create),
    M("rsnTypeGetNativeData", "(JJ[J)V", type_data),
    M("rsnAllocationCreateTyped", "(JJIIJ)J", allocation_create),
    M("rsnAllocationCreateFromBitmap", "(JJI" BITMAP "I)J", allocation_of_bitmap),
    M("rsnAllocationCreateBitmapBackedAllocation", "(JJI" BITMAP "I)J", allocation_in_bitmap),
    M("rsnAllocationCopyFromBitmap", "(JJ" BITMAP ")V", allocation_from_bitmap),
    M("rsnAllocationCopyToBitmap", "(JJ" BITMAP ")V", allocation_to_bitmap),
    M("rsnAllocationGetType", "(JJ)J", allocation_type),
    M("rsnAllocationData1D", "(JJIII" OBJECT "IIIZ)V", allocation_write1),
    M("rsnAllocationData2D", "(JJIIIIII" OBJECT "IIIZ)V", allocation_write2),
    M("rsnAllocationData2D", "(JJIIIIIIJIIII)V", allocation_copy2),
    M("rsnAllocationData3D", "(JJIIIIIII" OBJECT "IIIZ)V", allocation_write3),
    M("rsnAllocationData3D", "(JJIIIIIIIJIIII)V", allocation_copy3),
    M("rsnAllocationRead", "(JJ" OBJECT "IIZ)V", allocation_read),
    M("rsnAllocationRead1D", "(JJIII" OBJECT "IIIZ)V", allocation_read1),
    M("rsnAllocationRead2D", "(JJIIIIII" OBJECT "IIIZ)V", allocation_read2),
    M("rsnAllocationRead3D", "(JJIIIIIII" OBJECT "IIIZ)V", allocation_read3),
    M("rsnAllocationElementData", "(JJIIIII[BI)V", allocation_write_part),
    M("rsnAllocationElementRead", "(JJIIIII[BI)V", allocation_read_part),
    M("rsnAllocationGetByteBuffer", "(JJ[JIII)Ljava/nio/ByteBuffer;", allocation_buffer),
    M("rsnAllocationSyncAll", "(JJI)V", allocation_sync),
    M("rsnAllocationGenerateMipmaps", "(JJ)V", allocation_mipmaps),
    M("rsnAllocationSetSurface", "(JJLandroid/view/Surface;)V", allocation_set_surface),
    M("rsnAllocationIoSend", "(JJ)V", allocation_send),
    M("rsnAllocationGetSurface", "(JJ)Landroid/view/Surface;", allocation_surface),
    M("rsnScriptCCreate", "(J" STRING STRING "[BI)J", script_create_own),
    M("rsnScriptIntrinsicCreate", "(JIJ)J", script_create),
    M("rsnScriptSetVarI", "(JJII)V", script_set<jint>),
    M("rsnScriptSetVarJ", "(JJIJ)V", script_set<jlong>),
    M("rsnScriptSetVarF", "(JJIF)V", script_set<jfloat>),
    M("rsnScriptSetVarD", "(JJID)V", script_set<jdouble>),
    M("rsnScriptSetVarV", "(JJI[B)V", script_set_bytes),
    M("rsnScriptSetVarVE", "(JJI[BJ[I)V", script_set_bytes),
    M("rsnScriptSetVarObj", "(JJIJ)V", script_set_object),
    M("rsnScriptForEach", "(JJI[JJ[B[I)V", script_for_each),
    M("rsnScriptKernelIDCreate", "(JJII)J", script_kernel),
    M("rsnScriptFieldIDCreate", "(JJI)J", script_field),
    M("rsnScriptGroupCreate", "(J[J[J[J[J[J)J", group_create),
    M("rsnScriptGroupSetInput", "(JJJJ)V", group_set_in),
    M("rsnScriptGroupSetOutput", "(JJJJ)V", group_set_out),
    M("rsnScriptGroupExecute", "(JJ)V", group_run),
    M("rsnClosureCreate", "(JJJ[J[J[I[J[J)J", closure_create),
    M("rsnClosureSetArg", "(JJIJI)V", closure_set_argument),
    M("rsnClosureSetGlobal", "(JJJJI)V", closure_set_global),
    M("rsnScriptGroup2Create", "(J" STRING STRING "[J)J", closures_create),
    M("rsnScriptGroup2Execute", "(JJ)V", closures_run),
    M("rsnSamplerCreate", "(JIIIIIF)J", sampler_create),
};

}  // namespace

/// System.loadLibrary("rs_jni"), from RenderScript's static initializer.
void andropkg_load_renderscript(JNIEnv* env) {
  const char* kClass = "android/renderscript/RenderScript";
  andropkg_media::RegisterNativeDefaults(env, kClass);
  andropkg_media::RegisterDeclared(env, kClass, kMethods, static_cast<int>(std::size(kMethods)));
}
