// Lets MediaCodec open an encoder and a decoder that the phone has but leaves out of its codec list, by looking them up
// under the names of ones that are on the list. Only this process is changed.
// Android offers no way to do this, so it relies on private layouts, and checks each one before changing anything.
#include <elf.h>
#include <jni.h>
#include <link.h>
#include <string>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

namespace {

struct Search { const char *library, *symbol; void *found; };

uint32_t gnuHash(const char *s) { uint32_t h = 5381; for (; *s; s++) h = h * 33 + uint8_t(*s); return h; }

int visit(dl_phdr_info *info, size_t, void *data) {
    auto &search = *static_cast<Search *>(data);
    const size_t n = info->dlpi_name ? strlen(info->dlpi_name) : 0, m = strlen(search.library);
    if (n < m || strcmp(info->dlpi_name + n - m, search.library) != 0) return 0;
    const ElfW(Dyn) *dyn = nullptr;
    for (int i = 0; i < info->dlpi_phnum; i++)
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) dyn = reinterpret_cast<const ElfW(Dyn) *>(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
    const ElfW(Sym) *symbols = nullptr; const char *strings = nullptr; const uint32_t *hash = nullptr;
    for (; dyn && dyn->d_tag != DT_NULL; dyn++) {
        const auto at = info->dlpi_addr + dyn->d_un.d_ptr;
        if (dyn->d_tag == DT_SYMTAB) symbols = reinterpret_cast<const ElfW(Sym) *>(at);
        if (dyn->d_tag == DT_STRTAB) strings = reinterpret_cast<const char *>(at);
        if (dyn->d_tag == DT_GNU_HASH) hash = reinterpret_cast<const uint32_t *>(at);
    }
    if (!symbols || !strings || !hash) return 0;
    const uint32_t buckets = hash[0], first = hash[1], bloom = hash[2], wanted = gnuHash(search.symbol);
    const uint32_t *bucket = hash + 4 + bloom * (sizeof(ElfW(Addr)) / 4), *chain = bucket + buckets;
    for (uint32_t i = bucket[wanted % buckets]; i >= first; i++) {
        const uint32_t h = chain[i - first];
        if ((h | 1) == (wanted | 1) && strcmp(strings + symbols[i].st_name, search.symbol) == 0 && symbols[i].st_value) {
            search.found = reinterpret_cast<void *>(info->dlpi_addr + symbols[i].st_value);
            return 1;
        }
        if (h & 1) break;
    }
    return 0;
}

void *find(const char *library, const char *symbol) { Search s{library, symbol, nullptr}; dl_iterate_phdr(visit, &s); return s.found; }

// A smart pointer returned through memory because it isn't trivial. Not released here.
struct Pointer { void **object; Pointer(const Pointer &); ~Pointer(); };
Pointer::~Pointer() {}

// The list's table: 2 destructors, onAsBinder, descriptor, countCodecs, getCodecInfo, settings, findByType, findByName.
constexpr int kGetInfo = 5, kFindByName = 8, kSlots = 9;
using FindByName = ssize_t (*)(const void *, const char *);
using GetInfo = Pointer (*)(const void *, size_t);

// The names without their last word: "encoder" or "decoder".
std::string hidden, listed;
FindByName originalFind;
GetInfo originalInfo;
thread_local std::string wanted; // the hidden codec being looked up, or empty

// A codec's description starts with its reference count (16 bytes), then its public name and the name its maker uses.
struct Text { char *characters; size_t length, capacity; };
struct Info { void *base[2]; Text name, makerName; };

bool is(const Text &text, const std::string &s) { return text.length == s.size() && s == text.characters; }
void set(Text &text, const std::string &s) { free(text.characters); text = {strdup(s.c_str()), s.size(), s.size() + 1}; }

ssize_t findByName(const void *self, const char *name) {
    wanted = strncmp(name, hidden.c_str(), hidden.size()) == 0 ? name : "";
    return originalFind(self, wanted.empty() ? name : (listed + (name + hidden.size())).c_str());
}

Pointer getInfo(const void *self, size_t index) {
    Pointer info = originalInfo(self, index);
    if (!wanted.empty() && info.object) {
        auto *codec = reinterpret_cast<Info *>(info.object);
        set(codec->name, wanted); set(codec->makerName, wanted);
    }
    wanted.clear();
    return info;
}

}

// Returns what stopped it, or null when the codecs can be opened.
extern "C" JNIEXPORT jstring JNICALL Java_com_ultracam_camera_HiddenApv_install(JNIEnv *env, jobject, jstring from, jstring to) {
    if (originalFind) return nullptr;
    const char *a = env->GetStringUTFChars(from, nullptr), *b = env->GetStringUTFChars(to, nullptr);
    hidden = a; listed = b; env->ReleaseStringUTFChars(from, a); env->ReleaseStringUTFChars(to, b);
    void *getInstance = find("/libstagefright.so", "_ZN7android14MediaCodecList11getInstanceEv");
    if (!getInstance) return env->NewStringUTF("the codec list isn't reachable");
    Pointer list = reinterpret_cast<Pointer (*)()>(getInstance)();
    if (!list.object) return env->NewStringUTF("no codec list");
    void **table = static_cast<void **>(*list.object);
    for (int i = 0; i < kSlots; i++) if (!table[i]) return env->NewStringUTF("the table is too short");
    if (table[kSlots]) return env->NewStringUTF("the table is too long");
    const auto lookup = reinterpret_cast<FindByName>(table[kFindByName]);
    const auto info = reinterpret_cast<GetInfo>(table[kGetInfo]);
    for (const char *kind : {"encoder", "decoder"}) {
        const std::string known = listed + kind;
        const ssize_t index = lookup(list.object, known.c_str());
        if (index < 0 || lookup(list.object, (hidden + kind).c_str()) >= 0) return env->NewStringUTF("the lookup doesn't behave as expected");
        Pointer sample = info(list.object, size_t(index));
        const auto *codec = reinterpret_cast<const Info *>(sample.object);
        if (!codec || !is(codec->name, known) || !is(codec->makerName, known)) return env->NewStringUTF("a codec's description has another layout");
    }
    const auto page = uintptr_t(sysconf(_SC_PAGESIZE));
    const auto start = reinterpret_cast<uintptr_t>(&table[kGetInfo]) & ~(page - 1), end = reinterpret_cast<uintptr_t>(&table[kSlots]);
    if (mprotect(reinterpret_cast<void *>(start), end - start, PROT_READ | PROT_WRITE) != 0) return env->NewStringUTF("the table can't be changed");
    originalInfo = info; originalFind = lookup;
    table[kGetInfo] = reinterpret_cast<void *>(getInfo);
    table[kFindByName] = reinterpret_cast<void *>(findByName);
    mprotect(reinterpret_cast<void *>(start), end - start, PROT_READ);
    return nullptr;
}
