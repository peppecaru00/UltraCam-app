// What the programs here share to read .ucraw clips. The format is described in ucraw.h.
#pragma once

#include "ucraw.h"

#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <mutex>
#include <string>
#include <system_error>
#ifdef _WIN32
#include <windows.h>
#endif

namespace fs = std::filesystem;

/** A file that is closed at the end, for more than 2 GB and any name. */
class File {
    FILE *f;
public:
    File(const fs::path &path, bool create) {
#ifdef _WIN32
        f = _wfopen(path.c_str(), create ? L"wbxN" : L"rbN");
#else
        f = fopen(path.c_str(), create ? "wbx" : "rb");
#endif
    }
    ~File() { if (f) fclose(f); }
    File(const File &) = delete;
    explicit operator bool() const { return f; }

    bool read(uint64_t at, void *to, size_t bytes) {
#ifdef _WIN32
        return _fseeki64(f, int64_t(at), SEEK_SET) == 0 && fread(to, 1, bytes, f) == bytes;
#else
        return fseeko(f, off_t(at), SEEK_SET) == 0 && fread(to, 1, bytes, f) == bytes;
#endif
    }
    bool write(const void *from, size_t bytes) { return fwrite(from, 1, bytes, f) == bytes; }
    bool close() {
        const bool good = fclose(f) == 0;
        f = nullptr;
        return good;
    }
};

/** For messages. */
inline std::string text(const fs::path &path) {
    const auto name = path.u8string();
    return {name.begin(), name.end()};
}

/** A file that could not be completed is removed. */
inline bool save(const fs::path &path, const uint8_t *data, size_t bytes) {
    File out(path, true);
    if (!out) return false;
    if (out.write(data, bytes) && out.close()) return true;
    out.close();
    std::error_code ignored;
    fs::remove(path, ignored);
    return false;
}

enum class Part { NONE, GOOD, DAMAGED, NOT_SAVED };

/** Copies what is in a chunk, like the sound, into a file of its own. */
inline Part savePart(File &file, const ucraw::Place &place, const fs::path &path) {
    if (place.at == 0) return Part::NONE;
    File out(path, true);
    if (!out) return Part::NOT_SAVED;
    std::vector<uint8_t> block(1 << 20);
    uint64_t sum = ucraw::checksum(reinterpret_cast<const uint8_t *>(&place.head), sizeof place.head), at = place.at + sizeof place.head, stored;
    for (uint64_t left = place.head.bytes; left > 0;) {
        const size_t part = size_t(std::min<uint64_t>(left, block.size())), whole = size_t(ucraw::aligned(part));
        if (!file.read(at, block.data(), whole)) return Part::DAMAGED;
        if (!out.write(block.data(), part)) return Part::NOT_SAVED;
        sum = ucraw::checksum(block.data(), whole, sum);
        at += whole;
        left -= part;
    }
    if (!out.close()) return Part::NOT_SAVED;
    return file.read(at, &stored, 8) && stored == sum ? Part::GOOD : Part::DAMAGED;
}

/** ffmpeg, with a pipe to what it reads or from what it writes. No window opens for it. */
class Ffmpeg {
#ifdef _WIN32
    HANDLE process = nullptr;
#endif
public:
    FILE *pipe = nullptr;

    /** What it has to say goes into the file [messages], if there is one. */
    Ffmpeg(const std::string &arguments, bool reads, const char *messages = nullptr) {
#ifdef _WIN32
        static std::mutex one; // a program started at the same moment would get these pipes too
        const std::lock_guard<std::mutex> hold(one);
        SECURITY_ATTRIBUTES passed{sizeof passed, nullptr, TRUE};
        HANDLE from, to;
        if (!CreatePipe(&from, &to, &passed, 1 << 20)) return;
        const HANDLE ours = reads ? to : from, theirs = reads ? from : to;
        SetHandleInformation(ours, HANDLE_FLAG_INHERIT, 0);
        const auto open = [&](const char *name) { return CreateFileA(name, GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &passed, name == messages ? CREATE_ALWAYS : OPEN_EXISTING, 0, nullptr); };
        const HANDLE nothing = open("NUL"), said = messages ? open(messages) : nothing;
        STARTUPINFOA how{};
        how.cb = sizeof how;
        how.dwFlags = STARTF_USESTDHANDLES;
        how.hStdInput = reads ? theirs : nothing;
        how.hStdOutput = reads ? nothing : theirs;
        how.hStdError = said;
        PROCESS_INFORMATION made{};
        std::string command = "ffmpeg -v error " + arguments;
        const bool runs = CreateProcessA(nullptr, command.data(), nullptr, nullptr, TRUE, CREATE_NO_WINDOW, nullptr, nullptr, &how, &made);
        CloseHandle(theirs);
        CloseHandle(nothing);
        if (messages) CloseHandle(said);
        if (!runs) {
            CloseHandle(ours);
            return;
        }
        CloseHandle(made.hThread);
        process = made.hProcess;
        pipe = _fdopen(_open_osfhandle(intptr_t(ours), _O_BINARY), reads ? "wb" : "rb");
#else
        pipe = popen(("ffmpeg -v error " + arguments + (messages ? std::string(" 2>") + messages : "")).c_str(), reads ? "w" : "r");
#endif
    }
    ~Ffmpeg() { close(); }
    Ffmpeg(const Ffmpeg &) = delete;

    /** Whether it did everything it was asked to. */
    bool close() {
#ifdef _WIN32
        if (pipe) fclose(pipe);
        pipe = nullptr;
        DWORD code = 1;
        if (process) {
            WaitForSingleObject(process, INFINITE);
            GetExitCodeProcess(process, &code);
            CloseHandle(process);
        }
        process = nullptr;
        return code == 0;
#else
        const int code = pipe ? pclose(pipe) : 1;
        pipe = nullptr;
        return code == 0;
#endif
    }
};

/** Whether there is an ffmpeg that can read the pictures of the phone's APV encoder. */
inline bool decodesApv() {
    Ffmpeg asked("-h decoder=apv", false);
    std::string said;
    char part[4096];
    for (size_t n; asked.pipe && (n = fread(part, 1, sizeof part, asked.pipe)) > 0;) said.append(part, n);
    return said.find("Decoder apv") != std::string::npos;
}

/**
 * Has ffmpeg decode [pictures] and calls [use] with each. It runs in the clip's new folder, so no name of the user's
 * gets into the command, or else with its file in [folder]. [group] is different for each call. Returns how many came out.
 */
template <class Use> size_t decode(const std::vector<uint8_t> &pictures, size_t group, const ucraw::Frame &f, size_t count, Use &&use, const fs::path &folder = {}) {
    const fs::path file = folder / ("~" + std::to_string(group) + ".apv");
    const ucraw::Coded coded(f);
    const size_t luma = size_t(coded.width) * coded.height;
    std::vector<uint16_t> picture(luma * 2);
    size_t done = 0;
    if (!save(file, pictures.data(), pictures.size())) return 0;
    Ffmpeg made("-threads 1 -i \"" + text(file) + "\" -f rawvideo -pix_fmt yuv422p10le -", false);
    while (made.pipe && done < count && fread(picture.data(), 2, picture.size(), made.pipe) == picture.size()) {
        use(done++, ucraw::Planes{picture.data(), &picture[luma], &picture[luma + luma / 2], coded.width, coded.width / 2, 1, 0});
    }
    made.close();
    std::error_code ignored;
    fs::remove(file, ignored);
    return done;
}
