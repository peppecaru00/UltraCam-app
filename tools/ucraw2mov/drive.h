// Shows clips as folders of CinemaDNG files on a drive of their own, so that editors open them without converting. Nothing of it is on a disk.
// The drive is made by WinFsp - Windows File System Proxy, Copyright (C) Bill Zissimopoulos, https://github.com/winfsp/winfsp, which has to be installed.
#pragma once

#include "folder.h"

#include <array>
#include <shared_mutex>
#include <unordered_map>

#include <sddl.h>
// MinGW has this as a macro, which WinFsp's header declares as a function.
#pragma push_macro("_ReadWriteBarrier")
#undef _ReadWriteBarrier
#include <winfsp/winfsp.h>
#pragma pop_macro("_ReadWriteBarrier")

class Drive {
    /** A folder and the names in it, as Windows wants them. */
    struct Shown {
        std::unique_ptr<Folder> folder;
        std::wstring name;
        std::vector<std::wstring> names;
        std::unordered_map<std::wstring, size_t> places;
        uint64_t time;
    };
    /** What a path means. [clip] -1 is the drive itself, [file] -1 the clip's folder. */
    struct Node { ptrdiff_t clip = -1, file = -1; };

    std::vector<std::unique_ptr<Shown>> clips; // only ever gets longer
    std::shared_mutex lock;
    FSP_FILE_SYSTEM *system = nullptr;
    PSECURITY_DESCRIPTOR rights = nullptr;
    ULONG rightsBytes = 0;

    static HMODULE module() {
        static const HMODULE it = [] { void *found = nullptr; return NT_SUCCESS(FspLoad(&found)) ? HMODULE(found) : nullptr; }();
        return it;
    }
    /** The functions are looked up, so that the program also runs without WinFsp. */
    template <class F> static F *call(const char *name) { return reinterpret_cast<F *>(reinterpret_cast<void *>(GetProcAddress(module(), name))); }
#define WINFSP(function) call<decltype(function)>(#function)

    static std::wstring wide(const std::string &utf8) { return fs::path(std::u8string(utf8.begin(), utf8.end())).wstring(); }
    /** Windows takes upper and lower case for the same. */
    static std::wstring key(std::wstring name) {
        CharLowerBuffW(name.data(), DWORD(name.size()));
        return name;
    }
    static Drive &of(FSP_FILE_SYSTEM *system) { return *static_cast<Drive *>(system->UserContext); }
    static void *pack(Node n) { return reinterpret_cast<void *>(uintptr_t(n.clip + 1) << 32 | uintptr_t(n.file + 2)); }
    static Node unpack(void *context) { return {ptrdiff_t(uintptr_t(context) >> 32) - 1, ptrdiff_t(uintptr_t(context) & 0xFFFFFFFF) - 2}; }

    Shown &clip(Node n) {
        const std::shared_lock hold(lock);
        return *clips[size_t(n.clip)];
    }

    NTSTATUS find(std::wstring path, Node &n) {
        n = {};
        while (!path.empty() && path.front() == L'\\') path.erase(0, 1);
        if (path.empty()) return STATUS_SUCCESS;
        const size_t slash = path.find(L'\\');
        const std::wstring folder = key(path.substr(0, slash));
        {
            const std::shared_lock hold(lock);
            for (size_t i = 0; i < clips.size(); i++) if (key(clips[i]->name) == folder) n.clip = ptrdiff_t(i);
        }
        if (n.clip < 0) return slash == std::wstring::npos ? STATUS_OBJECT_NAME_NOT_FOUND : STATUS_OBJECT_PATH_NOT_FOUND;
        if (slash == std::wstring::npos) return STATUS_SUCCESS;
        const auto &places = clip(n).places;
        const auto at = places.find(key(path.substr(slash + 1)));
        if (at == places.end()) return STATUS_OBJECT_NAME_NOT_FOUND;
        n.file = ptrdiff_t(at->second);
        return STATUS_SUCCESS;
    }

    void about(Node n, FSP_FSCTL_FILE_INFO &info) {
        info = {};
        info.FileAttributes = n.file < 0 ? FILE_ATTRIBUTE_DIRECTORY : FILE_ATTRIBUTE_READONLY;
        if (n.clip >= 0) info.CreationTime = info.LastAccessTime = info.LastWriteTime = info.ChangeTime = clip(n).time;
        if (n.file >= 0) info.FileSize = info.AllocationSize = clip(n).folder->files[size_t(n.file)].bytes;
        info.IndexNumber = uint64_t(uintptr_t(pack(n)));
    }

    NTSTATUS copyRights(PSECURITY_DESCRIPTOR to, SIZE_T *bytes) const {
        if (!bytes) return STATUS_SUCCESS;
        const bool fits = *bytes >= rightsBytes;
        *bytes = rightsBytes;
        if (!fits) return STATUS_BUFFER_OVERFLOW;
        if (to) memcpy(to, rights, rightsBytes);
        return STATUS_SUCCESS;
    }

    static NTSTATUS volume(FSP_FILE_SYSTEM *, FSP_FSCTL_VOLUME_INFO *info) {
        static constexpr wchar_t LABEL[] = L"UltraCam";
        info->TotalSize = 1ull << 40;
        info->FreeSize = 0;
        info->VolumeLabelLength = sizeof LABEL - sizeof *LABEL;
        memcpy(info->VolumeLabel, LABEL, info->VolumeLabelLength);
        return STATUS_SUCCESS;
    }
    static NTSTATUS byName(FSP_FILE_SYSTEM *system, PWSTR path, PUINT32 attributes, PSECURITY_DESCRIPTOR to, SIZE_T *bytes) {
        Node n;
        if (const NTSTATUS wrong = of(system).find(path, n); !NT_SUCCESS(wrong)) return wrong;
        if (attributes) *attributes = n.file < 0 ? FILE_ATTRIBUTE_DIRECTORY : FILE_ATTRIBUTE_READONLY;
        return of(system).copyRights(to, bytes);
    }
    static NTSTATUS openFile(FSP_FILE_SYSTEM *system, PWSTR path, UINT32, UINT32, PVOID *context, FSP_FSCTL_FILE_INFO *info) {
        Node n;
        if (const NTSTATUS wrong = of(system).find(path, n); !NT_SUCCESS(wrong)) return wrong;
        *context = pack(n);
        of(system).about(n, *info);
        return STATUS_SUCCESS;
    }
    static void closeFile(FSP_FILE_SYSTEM *, PVOID) {}
    static NTSTATUS readFile(FSP_FILE_SYSTEM *system, PVOID context, PVOID to, UINT64 at, ULONG bytes, PULONG done) {
        const Node n = unpack(context);
        if (n.file < 0) return STATUS_INVALID_DEVICE_REQUEST;
        const int got = of(system).clip(n).folder->read(size_t(n.file), at, to, bytes);
        *done = ULONG(std::max(got, 0));
        return got < 0 ? STATUS_FILE_CORRUPT_ERROR : got == 0 && bytes ? STATUS_END_OF_FILE : STATUS_SUCCESS;
    }
    static NTSTATUS infoOf(FSP_FILE_SYSTEM *system, PVOID context, FSP_FSCTL_FILE_INFO *info) {
        of(system).about(unpack(context), *info);
        return STATUS_SUCCESS;
    }
    static NTSTATUS rightsOf(FSP_FILE_SYSTEM *system, PVOID, PSECURITY_DESCRIPTOR to, SIZE_T *bytes) { return of(system).copyRights(to, bytes); }

    /** [after] is the last name that there was room for before. */
    static NTSTATUS list(FSP_FILE_SYSTEM *system, PVOID context, PWSTR, PWSTR after, PVOID buffer, ULONG length, PULONG done) {
        Drive &drive = of(system);
        const Node n = unpack(context);
        const auto add = WINFSP(FspFileSystemAddDirInfo);
        const auto give = [&](const std::wstring &name, Node what) {
            alignas(FSP_FSCTL_DIR_INFO) uint8_t room[sizeof(FSP_FSCTL_DIR_INFO) + 255 * sizeof(wchar_t)];
            const auto entry = reinterpret_cast<FSP_FSCTL_DIR_INFO *>(room);
            const size_t bytes = std::min<size_t>(name.size(), 255) * sizeof(wchar_t);
            memset(room, 0, sizeof(FSP_FSCTL_DIR_INFO));
            entry->Size = UINT16(sizeof(FSP_FSCTL_DIR_INFO) + bytes);
            drive.about(what, entry->FileInfo);
            memcpy(entry->FileNameBuf, name.data(), bytes);
            return bool(add(entry, buffer, length, done));
        };
        if (n.clip < 0) {
            size_t count;
            { const std::shared_lock hold(drive.lock); count = drive.clips.size(); }
            Node from;
            if (after && !NT_SUCCESS(drive.find(after, from))) return STATUS_INVALID_PARAMETER;
            for (size_t i = after ? size_t(from.clip) + 1 : 0; i < count; i++) if (const Node one{ptrdiff_t(i), -1}; !give(drive.clip(one).name, one)) return STATUS_SUCCESS;
        } else {
            const Shown &shown = drive.clip(n);
            const std::wstring last = after ? after : L"";
            size_t i = 0;
            if (last.empty() && !give(L".", n)) return STATUS_SUCCESS;
            if ((last.empty() || last == L".") && !give(L"..", {})) return STATUS_SUCCESS;
            if (!last.empty() && last != L"." && last != L"..") {
                const auto at = shown.places.find(key(last));
                if (at == shown.places.end()) return STATUS_INVALID_PARAMETER;
                i = at->second + 1;
            }
            for (; i < shown.names.size(); i++) if (!give(shown.names[i], {n.clip, ptrdiff_t(i)})) return STATUS_SUCCESS;
        }
        add(nullptr, buffer, length, done); // that was all
        return STATUS_SUCCESS;
    }

public:
    /** Like "Z:". */
    std::wstring letter;

    static bool installed() { return module(); }

    /** Throws std::runtime_error when there can't be a drive. */
    Drive() {
        if (!installed()) throw std::runtime_error("needs WinFsp. Get it from winfsp.dev.");
        if (!ConvertStringSecurityDescriptorToSecurityDescriptorW(L"O:WDG:WDD:P(A;;0x1200a9;;;WD)", SDDL_REVISION_1, &rights, &rightsBytes)) throw std::runtime_error("Windows refused the drive.");
        static const FSP_FILE_SYSTEM_INTERFACE CALLS = [] {
            FSP_FILE_SYSTEM_INTERFACE calls{};
            calls.GetVolumeInfo = volume;
            calls.GetSecurityByName = byName;
            // WinFsp opens nothing without these two.
            calls.Create = [](FSP_FILE_SYSTEM *, PWSTR, UINT32, UINT32, UINT32, PSECURITY_DESCRIPTOR, UINT64, PVOID *, FSP_FSCTL_FILE_INFO *) -> NTSTATUS { return STATUS_MEDIA_WRITE_PROTECTED; };
            calls.Overwrite = [](FSP_FILE_SYSTEM *, PVOID, UINT32, BOOLEAN, UINT64, FSP_FSCTL_FILE_INFO *) -> NTSTATUS { return STATUS_MEDIA_WRITE_PROTECTED; };
            calls.Open = openFile;
            calls.Close = closeFile;
            calls.Read = readFile;
            calls.GetFileInfo = infoOf;
            calls.GetSecurity = rightsOf;
            calls.ReadDirectory = list;
            return calls;
        }();
        FSP_FSCTL_VOLUME_PARAMS how{};
        how.Version = sizeof how;
        how.SectorSize = 4096;
        how.SectorsPerAllocationUnit = 1;
        how.MaxComponentLength = 255;
        how.VolumeSerialNumber = 0x55434D; // "UCM"
        how.FileInfoTimeout = INFINITE; // the files never change, so Windows may keep what it has read
        how.DirInfoTimeoutValid = 1; // but there can be more clips
        how.CasePreservedNames = how.UnicodeOnDisk = how.PersistentAcls = how.ReadOnlyVolume = 1;
        wcscpy(how.FileSystemName, L"UltraCam");
        std::wstring device = L"" FSP_FSCTL_DISK_DEVICE_NAME;
        NTSTATUS wrong = WINFSP(FspFileSystemCreate)(device.data(), &how, &CALLS, &system);
        if (NT_SUCCESS(wrong)) {
            system->UserContext = this;
            wrong = WINFSP(FspFileSystemSetMountPoint)(system, nullptr); // the last free letter
            if (NT_SUCCESS(wrong)) wrong = WINFSP(FspFileSystemStartDispatcher)(system, 0);
        }
        if (!NT_SUCCESS(wrong)) {
            if (system) WINFSP(FspFileSystemDelete)(system);
            LocalFree(rights);
            char code[16];
            snprintf(code, sizeof code, "%08lx", long(wrong));
            throw std::runtime_error(std::string("Windows refused the drive (") + code + ").");
        }
        letter = system->MountPoint;
    }
    ~Drive() {
        WINFSP(FspFileSystemStopDispatcher)(system);
        WINFSP(FspFileSystemDelete)(system);
        LocalFree(rights);
    }
    Drive(const Drive &) = delete;

    /** Returns the clip's folder on the drive. Throws std::runtime_error when it can't be shown. */
    fs::path add(const fs::path &file) {
        auto shown = std::make_unique<Shown>();
        shown->folder = std::make_unique<Folder>(file);
        for (const auto &entry : shown->folder->files) {
            shown->names.push_back(wide(entry.name));
            shown->places.emplace(key(shown->names.back()), shown->names.size() - 1);
        }
        WIN32_FILE_ATTRIBUTE_DATA data{};
        GetFileAttributesExW(file.c_str(), GetFileExInfoStandard, &data);
        shown->time = uint64_t(data.ftLastWriteTime.dwHighDateTime) << 32 | data.ftLastWriteTime.dwLowDateTime;
        const std::unique_lock hold(lock);
        // Clips from different folders can have the same name.
        const auto taken = [&](const std::wstring &name) { return std::any_of(clips.begin(), clips.end(), [&](const auto &other) { return key(other->name) == key(name); }); };
        for (int n = 1; shown->name.empty() || taken(shown->name); n++) shown->name = wide(shown->folder->name) + (n > 1 ? L" (" + std::to_wstring(n) + L")" : L"");
        clips.push_back(std::move(shown));
        return fs::path(letter + L"\\") / clips.back()->name;
    }
#undef WINFSP
};
