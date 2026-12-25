// andropkg: ART's compiler in the process that asks for it (compiler.h).
#include "compiler.h"

#include <fcntl.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/sysctl.h>
#include <unistd.h>
#include <zlib.h>

#include <algorithm>
#include <atomic>
#include <memory>
#include <string>
#include <vector>

#include "android-base/logging.h"
#include "base/mem_map.h"
#include "base/zip_archive.h"
#include "dex/art_dex_file_loader.h"
#include "dex/dex_file.h"
#include "profile/profile_compilation_info.h"

extern "C" int andropkg_dex2oat(int argc, char** argv);  // dex2oat.cc

namespace art {

extern std::atomic<uint32_t> gAndropkgClassesDone[3];  // resolved, verified, compiled: compiler_driver.cc

namespace {

std::atomic<uint32_t> g_classes{0};  // that there are
std::atomic<bool> g_done{false};

// Little-endian values of a file that came with an app: never read past the end.
class Reader {
 public:
  Reader(const uint8_t* data, size_t size) : pos_(data), end_(data + size) {}
  template <typename T>
  T Get() {
    T value{};
    if (Has(sizeof(T))) {
      memcpy(&value, pos_, sizeof(T));
      pos_ += sizeof(T);
    }
    return value;
  }
  void Skip(size_t n) {
    if (Has(n)) pos_ += n;
  }
  bool Has(size_t n) {
    ok_ = ok_ && n <= static_cast<size_t>(end_ - pos_);
    return ok_;
  }
  const uint8_t* Pos() const { return pos_; }
  bool Ok() const { return ok_; }

 private:
  const uint8_t* pos_;
  const uint8_t* const end_;
  bool ok_ = true;
};

// The hot methods in the baseline profile of an APK, assets/dexopt/baseline.prof, added to `profile`.
// It is the file that androidx.profileinstaller unpacks on a phone: "pro\0", "010\0", the number of dex
// files, two sizes, then deflated: a header for each dex file, and for each its hot methods (with inline
// caches), its classes and two bits a method (run at startup, run later). Returns the number of methods.
size_t AddBaselineProfile(const std::vector<uint8_t>& file,
                          const std::vector<std::unique_ptr<const DexFile>>& dex_files,
                          ProfileCompilationInfo* profile,
                          std::string* note) {
  Reader head(file.data(), file.size());
  if (!head.Has(17) || memcmp(file.data(), "pro\0" "010\0", 8) != 0) {
    *note = "its baseline profile is of an unknown version";
    return 0;
  }
  head.Skip(8);
  const size_t count = head.Get<uint8_t>();
  uLongf size = head.Get<uint32_t>();
  const uint32_t packed = head.Get<uint32_t>();
  *note = "its baseline profile is damaged";
  if (size > (64u << 20) || !head.Has(packed)) return 0;
  std::vector<uint8_t> data(size);
  if (uncompress(data.data(), &size, head.Pos(), packed) != Z_OK || size != data.size()) return 0;

  struct Dex {
    uint32_t classes, region, checksum, methods;
  };
  std::vector<Dex> parts;
  Reader r(data.data(), data.size());
  for (size_t i = 0; i < count; i++) {
    const uint16_t name = r.Get<uint16_t>();
    Dex d;
    d.classes = r.Get<uint16_t>();
    d.region = r.Get<uint32_t>();
    d.checksum = r.Get<uint32_t>();
    d.methods = r.Get<uint32_t>();
    r.Skip(name);
    parts.push_back(d);
  }
  size_t found = 0;
  for (const Dex& d : parts) {
    if (!r.Has(d.region)) return found;
    const uint8_t* end = r.Pos() + d.region;
    std::vector<uint32_t> hot;
    uint32_t index = 0;
    while (r.Ok() && r.Pos() < end) {
      index += r.Get<uint16_t>();
      if (index < d.methods) hot.push_back(index);
      for (uint32_t caches = r.Get<uint16_t>(); caches != 0 && r.Ok(); caches--) {
        r.Skip(2);
        const uint8_t types = r.Get<uint8_t>();
        for (uint32_t t = (types == 6 || types == 7) ? 0 : types; t != 0 && r.Ok(); t--) {  // (6, 7: missing, too many)
          r.Skip(1);
          r.Skip(2 * r.Get<uint8_t>());
        }
      }
    }
    if (!r.Ok() || r.Pos() != end) return found;
    r.Skip(2 * d.classes + (2 * static_cast<size_t>(d.methods) + 7) / 8);
    // (By the checksum in the zip file, which is that of the DexFile.)
    for (const auto& dex : dex_files) {
      if (dex->GetLocationChecksum() == d.checksum && dex->NumMethodIds() == d.methods && !hot.empty() &&
          profile->AddMethodsForDex(ProfileCompilationInfo::MethodHotness::kFlagHot, dex.get(), hot.begin(), hot.end())) {
        found += hot.size();
        break;
      }
    }
  }
  if (found == 0) *note = "its baseline profile is of other dex files";
  return found;
}

// The methods that ran, as the runtime recorded them (runtime/art/method_profile.cc): pairs of a dex
// file's checksum and the index of a method. Returns their number.
size_t AddMethodsThatRan(const char* path, const std::vector<std::unique_ptr<const DexFile>>& dex_files,
                         ProfileCompilationInfo* profile) {
  struct stat st;
  int fd = path != nullptr ? open(path, O_RDONLY | O_CLOEXEC) : -1;
  if (fd < 0) return 0;
  std::vector<uint32_t> values;
  if (fstat(fd, &st) == 0 && st.st_size < (64 << 20)) values.resize(static_cast<size_t>(st.st_size) / 8 * 2);
  const ssize_t got = read(fd, values.data(), values.size() * 4);
  close(fd);
  values.resize(got > 0 ? static_cast<size_t>(got) / 8 * 2 : 0);
  size_t found = 0;
  for (const auto& dex : dex_files) {
    std::vector<uint32_t> hot;
    for (size_t i = 0; i < values.size(); i += 2) {
      if (values[i] == dex->GetLocationChecksum() && values[i + 1] < dex->NumMethodIds()) hot.push_back(values[i + 1]);
    }
    if (!hot.empty() &&
        profile->AddMethodsForDex(ProfileCompilationInfo::MethodHotness::kFlagHot, dex.get(), hot.begin(), hot.end())) {
      found += hot.size();
    }
  }
  return found;
}

std::string Megabytes(uint64_t bytes) {
  return std::to_string(bytes / 1000000) + "." + std::to_string(bytes / 100000 % 10) + " MB";
}

// How much of the app is compiled: says it in `note`, and adds the options for it to `args`.
int Choose(const AndropkgCompileJob& job, const std::string& prof, std::vector<std::string>* args, std::string* note) {
  // (The locations are what the runtime will call the files; a relative one is looked up next to the
  // machine code. AndroPkg's own directory is another one after each installation.)
  std::vector<std::unique_ptr<const DexFile>> dex_files;
  std::string error;
  ArtDexFileLoader loader(job.apk, job.name);
  if (!loader.Open(/*verify=*/ false, /*verify_checksum=*/ false, /*allow_no_dex_files=*/ true, &error, &dex_files)) {
    *note = error;
    return kAndropkgCompileFailed;
  }
  uint64_t size = 0;
  uint32_t classes = 0;
  for (const auto& dex : dex_files) {
    size += dex->Size();
    classes += dex->NumClassDefs();
  }
  if (classes == 0) {
    *note = "no dex code";
    return kAndropkgNotCompiled;
  }
  g_classes = classes;
  *note = Megabytes(size) + " of dex code";
  if (size <= job.whole) {
    args->push_back("--compiler-filter=speed");
    *note += ", compiled whole";
    return kAndropkgCompiled;
  }

  ProfileCompilationInfo profile;
  const size_t ran = AddMethodsThatRan(job.ran, dex_files, &profile);
  std::unique_ptr<ZipArchive> zip(ZipArchive::Open(job.apk, &error));
  std::unique_ptr<ZipEntry> entry(zip != nullptr ? zip->Find("assets/dexopt/baseline.prof", &error) : nullptr);
  std::string why = "no baseline profile";
  size_t baseline = 0;
  if (entry != nullptr && entry->GetUncompressedLength() < (64u << 20)) {
    std::vector<uint8_t> file(entry->GetUncompressedLength());
    if (entry->ExtractToMemory(file.data(), &why)) baseline = AddBaselineProfile(file, dex_files, &profile, &why);
  }
  if (ran + baseline == 0) {
    *note += ", left to the interpreter: " + why;
    return kAndropkgNotCompiled;
  }
  uint64_t written = 0;
  if (!profile.Save(prof, &written)) {
    *note = "could not write " + prof;
    return kAndropkgCompileFailed;
  }
  args->push_back("--compiler-filter=speed-profile");
  args->push_back("--profile-file=" + prof);
  *note += ", compiled in part: " + (baseline != 0 ? std::to_string(baseline) + " methods of its baseline profile" : why) +
           ", " + std::to_string(ran) + " that ran";
  return kAndropkgCompiledInPart;
}

int Compile(const AndropkgCompileJob& job, std::string* note) {
  const std::string prof = std::string(job.odex) + ".prof";
  std::vector<std::string> args = {
      "dex2oat", "--instruction-set=arm64", std::string("--android-root=") + job.android_root + "/system",
      "--base=0x70000000",  // (Checked, not used: there is no boot image.)
      "--runtime-arg", std::string("-Xbootclasspath:") + job.boot_class_path,
      "--runtime-arg", std::string("-Xbootclasspath-locations:") + job.boot_class_path,
      "--runtime-arg", "-Xms64m", "--runtime-arg", "-Xmx1024m",
      std::string("--dex-file=") + job.apk, std::string("--dex-location=") + job.name,
      std::string("--oat-file=") + job.odex, "--class-loader-context=PCL[]", "--no-watch-dog",
      // (Mini debug info needs liblzma. The invocation would put this computer's paths into the file.)
      "--no-generate-mini-debug-info", "--avoid-storing-invocation"};
  int cpus = 0;
  size_t cpus_size = sizeof(cpus);
  if (sysctlbyname("hw.activecpu", &cpus, &cpus_size, nullptr, 0) == 0 && cpus > 0) args.push_back("-j" + std::to_string(cpus));
  for (auto& n : gAndropkgClassesDone) n = 0;

  // (What this opens is closed again before dex2oat runs: its runtime ends with MemMap::Shutdown().)
  MemMap::Init();
  const int choice = Choose(job, prof, &args, note);
  if (choice != kAndropkgCompiled && choice != kAndropkgCompiledInPart) return choice;

  std::vector<char*> argv;
  for (std::string& a : args) argv.push_back(a.data());
  argv.push_back(nullptr);
  int code;
  {
    // (It logs its whole command line, for one.)
    android::base::ScopedLogSeverity errors(android::base::ERROR);
    code = andropkg_dex2oat(static_cast<int>(args.size()), argv.data());
  }
  unlink(prof.c_str());
  if (code != 0) {
    *note += ": failed, dex2oat's code " + std::to_string(code);
    return kAndropkgCompileFailed;
  }
  return choice;
}

}  // namespace
}  // namespace art

extern "C" __attribute__((visibility("default")))
int andropkg_compile(const AndropkgCompileJob* job, char* note, size_t note_size) {
  art::g_done = false;
  art::g_classes = 0;
  std::string text;
  const int result = art::Compile(*job, &text);
  if (result != kAndropkgCompiled && result != kAndropkgCompiledInPart) {
    const std::string odex = job->odex;
    unlink(odex.c_str());
    unlink((odex.substr(0, odex.rfind('.')) + ".vdex").c_str());
  }
  if (note != nullptr && note_size != 0) strlcpy(note, text.c_str(), note_size);
  art::g_done = true;
  return result;
}

extern "C" __attribute__((visibility("default"))) float andropkg_compile_progress() {
  if (art::g_done) return 1;
  const float classes = art::g_classes;
  if (classes == 0) return 0;
  // Shares of the time, as measured with a large program; the last part is writing the file.
  auto part = [&](int phase) { return std::min(1.0f, art::gAndropkgClassesDone[phase] / classes); };
  return 0.1f + 0.03f * part(0) + 0.07f * part(1) + 0.65f * part(2);
}
