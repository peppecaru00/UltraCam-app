// The window of UCRAW converter, with the gallery, the export menu and the list of exports of the phone app: GalleryScreen.kt, ExportPanel.kt and QueueScreen.kt.
// Included by ucraw2mov.cpp, after what it converts with.
#pragma once

#include "drive.h"
#include "glass.h"

#include <chrono>
#include <deque>
#include <set>

#include <commdlg.h>
#include <dwmapi.h>
#include <oleacc.h>
#include <shellapi.h>
#include <windowsx.h>

static std::wstring wide(const std::string &utf8) { return fs::path(std::u8string(utf8.begin(), utf8.end())).wstring(); }

// region What lies on the chosen one in a row, as in Drop.kt

/** At rest it is flat. When something else is chosen or the mouse takes it, it lifts off as a drop of clear glass, stretches the way it goes and swings when it stops. */
class Drop {
    Spring x, y, w, h;
    int on = -1;
    bool held = false, lying = false;
    float goalX = 0, goalY = 0;

    void goTo(float toX, float toY, Swing how) {
        x.go(goalX = toX, how);
        y.go(goalY = toY, how);
    }
    void lie() {
        lying = true; // but after a short tap it is seen as a drop first
        up.go(1, {0.2f});
    }

public:
    std::vector<Box> places; // in the row
    Spring up;
    std::vector<Spring> lights; // how much each has the colour of what is chosen
    Box row;
    std::function<void(int)> select;

    Drop() { x.close = y.close = w.close = h.close = 0.02f; }

    /** What it looks like now. */
    Box place() const {
        constexpr float FAST = 1100, STRETCH = 0.28f, GROWS = 6, BESIDE = 8;
        const float more = 2 * GROWS * up.value, sx = std::min(std::abs(x.speed) / FAST, 1.0f) * STRETCH, sy = std::min(std::abs(y.speed) / FAST, 1.0f) * STRETCH;
        const float wide = (w.value + more) * (1 + sx - sy / 2), high = (h.value + more) * (1 + sy - sx / 2);
        const float left = std::max(x.value - wide / 2, -BESIDE), right = std::min(x.value + wide / 2, row.w + BESIDE);
        return {row.x + left, row.y + y.value - high / 2, right - left, high};
    }

    /** Once for each picture. Whether it still moves. */
    bool step(int chosen, float dt) {
        if (places.empty()) return false;
        if (on < 0 || on >= int(places.size())) on = chosen;
        if (!held && on != chosen) {
            on = chosen;
            lie();
        }
        const Box &to = places[size_t(on)];
        if (w.value <= 0) {
            x.jump(goalX = to.middleX()), y.jump(goalY = to.middleY()), w.jump(to.w), h.jump(to.h);
        } else {
            w.go(to.w, SNAPPY), h.go(to.h, SNAPPY);
            if (!held && (goalX != to.middleX() || goalY != to.middleY())) goTo(to.middleX(), to.middleY(), {0.45f, 0.24f});
        }
        if (lying && up.value >= 0.9f) {
            lying = false;
            up.go(0, {0.5f, 0.25f});
        }
        bool moves = lying || held;
        for (Spring *one : {&x, &y, &w, &h, &up}) moves |= one->step(dt);
        // While the mouse has the drop, only what is below that has the colour.
        lights.resize(places.size());
        for (size_t i = 0; i < lights.size(); i++) {
            lights[i].go(int(i) == on && !held ? 1 : 0, SMOOTH);
            moves |= lights[i].step(dt);
        }
        return moves;
    }

    bool takes(float px, float py) const { return on >= 0 && on < int(places.size()) && places[size_t(on)].has(px - row.x, py - row.y); }
    void press() {
        held = true;
        lying = false;
        up.go(1, {0.25f, 0.2f});
    }
    /** Another line has to be reached, or the drop would jump there too early. */
    void drag(float px, float py) {
        if (!held) press();
        px -= row.x, py -= row.y;
        float least = INFINITY;
        for (size_t i = 0; i < places.size(); i++) {
            const Box &p = places[i];
            const float away = std::hypot(std::max(std::abs(px - p.middleX()) - p.w / 2, 0.0f), 2 * std::max(std::abs(py - p.middleY()) - p.h / 2, 0.0f));
            if (away < least) least = away, on = int(i);
        }
        // Along its line and not farther than to the ends of that, except for a little.
        const float line = places[size_t(on)].middleY();
        float first = INFINITY, last = -INFINITY;
        for (const Box &p : places) if (std::abs(p.middleY() - line) < 1) first = std::min(first, p.middleX()), last = std::max(last, p.middleX());
        const auto past = [](float beyond) { return 8 * beyond / (std::abs(beyond) + 32); };
        const float inside = std::clamp(px, first, last);
        goTo(inside + past(px - inside), line + past(py - line), {0.22f, 0.22f});
    }
    /** What it is over then is chosen with that. */
    void release() {
        if (!held) return;
        held = false;
        lie();
        if (select) select(on);
    }
    void leave() { held = false, lying = false, up.go(0, {0.4f}); }
};

// endregion

class Window {
    struct Clip {
        fs::path file;
        uint64_t taken = 0; // yyyymmddhhmmss
        std::wstring format, length;
        bool read = false, good = false, on = false, onDrive = false;
        Glimpse glimpse;
        ComPtr<ID2D1Bitmap1> picture;
        int life = -1;
        Spring there, seen, chosen;
        /** Its height for a width of 1, as wide as most are until it was read. */
        float tall() const { return glimpse.pixels.empty() ? 9 / 16.0f : float(glimpse.height) / float(glimpse.width); }
    };
    enum class Phase { WAITING, RUNNING, DONE, CANCELLED, FAILED };
    struct Task {
        Clip *clip;
        Wanted wanted;
        Phase phase = Phase::WAITING;
        int percent = 0, left = -1;
        std::wstring result;
        Spring there, done;
    };
    /** What can be clicked, chosen with the keyboard or read aloud. */
    struct Key {
        std::string id;
        std::wstring name;
        Box place;
        long role = ROLE_SYSTEM_PUSHBUTTON;
        std::function<void()> act;
        bool enabled = true, on = false, tip = false;
        std::string group; // the Tab key stops only once in it
    };
    struct Touched { Spring swell, light; bool back = false; };
    /** One text after the other in the same place. */
    struct Swap { std::wstring now, before; Spring in, out; };
    struct Digit { wchar_t now = 0, before = 0; Spring in; };
    struct Message { std::wstring text, action; std::function<void()> act; };

    static constexpr UINT READ = WM_APP, PROGRESS = WM_APP + 1, FINISHED = WM_APP + 2, NEXT = WM_APP + 3, ACT = WM_APP + 4;
    static constexpr float HEADER = 80, EDGE = 16;

    Canvas c;
    HWND window = nullptr;
    std::vector<std::unique_ptr<Clip>> clips; // newest first
    std::vector<std::unique_ptr<Task>> tasks;
    std::unique_ptr<Drive> drive;
    Message message;
    Wanted wanted;
    bool exporting = false, queue = false, informing = false;

    std::thread work, reading;
    std::atomic<bool> stop{false};
    std::deque<Clip *> unread;
    std::mutex lock;
    std::condition_variable more;
    bool over = false;

    std::vector<Key> keys, shown; // those of the picture that is being drawn and of the last one
    std::map<std::string, Touched> touches;
    std::map<std::string, Drop> drops;
    std::map<std::string, Spring> springs;
    Swap title;
    std::map<std::string, std::vector<Digit>> digits;
    std::string pressed, hovered, focused, tipped;
    bool byKeyboard = false, tracking = false, moving = false, dragged = false;
    Drop *pulled = nullptr;
    float mouseX = -1, mouseY = -1, pressX = 0, pressY = 0, gridHeight = 0, queueHeight = 0;
    int picture = 0;
    float dt = 0;
    int64_t before = 0;

    // region Motion and keys

    float live(Spring &s) {
        if (std::exchange(s.stepped, picture) != picture && s.step(dt)) moving = true;
        return s.value;
    }
    /** So much of something there is that comes and goes. */
    float there(const std::string &name, bool visible) {
        Spring &s = springs[name];
        s.go(visible ? 1 : 0, visible ? SMOOTH : AWAY);
        return live(s);
    }

    /** [swell] is 1 under the mouse and then goes back to 0, a little past it. The light is for the mouse that only points at it, and for the keyboard. */
    Touched &touch(const std::string &id) {
        Touched &t = touches[id];
        if (pressed == id) t.swell.go(1, TOUCH), t.back = true;
        else if (t.back && t.swell.value >= 0.97f) t.swell.go(0, BOUNCY), t.back = false; // a short tap is seen as well
        t.light.go(focused == id && byKeyboard ? 0.18f : hovered == id && !pulled ? 0.08f : 0, SMOOTH);
        live(t.swell);
        live(t.light);
        return t;
    }

    void roundKey(const std::string &id, int icon, const std::wstring &name, float x, float y, float there, bool enabled, std::function<void()> act) {
        if (there <= 0) return;
        const Box place{x, y, 48, 48};
        const Touched &t = touch(id);
        c.glass(place, PILL, t.swell.value, t.swell.value, there);
        c.fill(place.inset(2), PILL, faded(ENGRAVED, t.light.value * there));
        const float size = 24 * (1 + 0.08f * t.swell.value);
        Spring &dim = springs[id + " dim"];
        dim.go(enabled ? 1 : 0.4f, SMOOTH);
        const float much = live(dim);
        c.appearing(there, [&] { c.icon(icon, place.middle(size, size), faded(ENGRAVED, much)); });
        if (there > 0.5f) keys.push_back({id, name, place, ROLE_SYSTEM_PUSHBUTTON, std::move(act), enabled, false, true, ""});
    }

    /** Writing on glass. Its right end is at [right]. */
    float glassKey(const std::string &id, const std::wstring &words, float right, float y, float there, std::function<void()> act) {
        const float w = c.measure(words, Style::FORMAT).w + 26;
        const Box place{right - w, y + 6, w, 36};
        if (there <= 0) return w;
        const Touched &t = touch(id);
        c.glass(place, PILL, t.swell.value, t.swell.value, there);
        c.fill(place.inset(2), PILL, faded(ENGRAVED, t.light.value * there));
        c.appearing(there, [&] { c.textIn(place, words, Style::FORMAT, ENGRAVED); });
        if (there > 0.5f) keys.push_back({id, words, {place.x, y, w, 48}, ROLE_SYSTEM_PUSHBUTTON, std::move(act), true, false, false, ""});
        return w;
    }

    /** An icon without glass. */
    void plainKey(const std::string &id, int icon, const std::wstring &name, Box place, float size, std::function<void()> act) {
        const Touched &t = touch(id);
        c.fill(place.inset(2), PILL, faded(ENGRAVED, std::max(t.light.value, 0.18f * t.swell.value)));
        c.icon(icon, place.middle(size, size), ENGRAVED);
        keys.push_back({id, name, place, ROLE_SYSTEM_PUSHBUTTON, std::move(act), true, false, true, ""});
    }

    /** Only to be read aloud. */
    void spoken(const std::string &id, const std::wstring &name, Box place, long role = ROLE_SYSTEM_STATICTEXT) { keys.push_back({id, name, place, role, nullptr, false, false, false, ""}); }

    /** Nothing that was there before can be reached now, and a click beside what comes next does this. */
    void cover(std::function<void()> act) {
        keys.clear();
        keys.push_back({"cover", L"", c.room(), 0, std::move(act), true, false, false, ""});
    }

    /** Each digit rolls up to the next one by itself. */
    void rolling(const std::string &name, const std::wstring &words, Style style, float x, float y) {
        auto &those = digits[name];
        if (those.size() != words.size()) those.assign(words.size(), {});
        for (size_t i = 0; i < words.size(); i++) {
            Digit &d = those[i];
            if (d.now != words[i]) {
                d.in.jump(d.now ? 0.0f : 1.0f);
                d.before = std::exchange(d.now, words[i]);
                d.in.go(1, SNAPPY);
            }
            const float in = live(d.in), high = LETTERS[int(style)].line / 2;
            if (in < 1 && d.before) c.text({d.before}, style, x, y - in * high, faded(ENGRAVED, std::clamp(1 - in, 0.0f, 1.0f)));
            c.text({d.now}, style, x, y + (1 - in) * high, faded(ENGRAVED, std::min(in, 1.0f)));
            x += c.measure({d.now}, style).w;
        }
    }

    /** A large title. Only the number rolls when nothing else is new. */
    void heading(const std::wstring &words) {
        const auto wordsOnly = [](std::wstring all) { std::erase_if(all, iswdigit); return all; };
        if (wordsOnly(title.now) != wordsOnly(words)) {
            title.before = title.now;
            title.out.jump(title.in.value), title.out.go(0, AWAY);
            title.in.jump(title.now.empty() ? 1.0f : 0.0f), title.in.go(1, SMOOTH);
        }
        title.now = words;
        const float y = 40 - c.measure(words, Style::TITLE).h / 2;
        if (const float out = live(title.out); out > 0) c.appearing(out, [&] { rolling("before", title.before, Style::TITLE, EDGE, y); });
        c.appearing(live(title.in), [&] { rolling("now", title.now, Style::TITLE, EDGE, y); });
        spoken("title", words, {EDGE, 16, c.measure(words, Style::TITLE).w, 48});
    }

    void shadeHeader() { c.shade({0, 0, c.room().w, HEADER}, faded(BODY, 0.75f), faded(BODY, 0)); }

    // endregion
    // region Clips

    static std::wstring timer(int seconds) {
        wchar_t text[32];
        if (seconds >= 3600) swprintf(text, 32, L"%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
        else swprintf(text, 32, L"%02d:%02d", seconds / 60, seconds % 60);
        return text;
    }

    static uint64_t dayOf(const SYSTEMTIME &t) { return t.wYear * 10000ull + t.wMonth * 100 + t.wDay; }

    /** When it was recorded, which its name says. */
    static uint64_t takenAt(const fs::path &file) {
        const std::wstring name = file.stem().wstring();
        if (name.size() >= 18 && name.starts_with(L"UC_") && name[11] == L'_') {
            const std::wstring digits = name.substr(3, 8) + name.substr(12, 6);
            if (std::all_of(digits.begin(), digits.end(), iswdigit)) return std::stoull(digits);
        }
        WIN32_FILE_ATTRIBUTE_DATA about;
        SYSTEMTIME world, here;
        if (!GetFileAttributesExW(file.c_str(), GetFileExInfoStandard, &about) || !FileTimeToSystemTime(&about.ftLastWriteTime, &world) || !SystemTimeToTzSpecificLocalTime(nullptr, &world, &here)) return 0;
        return dayOf(here) * 1000000 + here.wHour * 10000ull + here.wMinute * 100 + here.wSecond;
    }

    static std::wstring dayName(uint64_t day) {
        SYSTEMTIME now, that{};
        FILETIME time;
        GetLocalTime(&now);
        if (day == dayOf(now)) return L"Today";
        SystemTimeToFileTime(&now, &time);
        const uint64_t before = (uint64_t(time.dwHighDateTime) << 32 | time.dwLowDateTime) - 864000000000ull;
        time = {DWORD(before), DWORD(before >> 32)};
        SYSTEMTIME yesterday;
        FileTimeToSystemTime(&time, &yesterday);
        if (day == dayOf(yesterday)) return L"Yesterday";
        that.wYear = WORD(day / 10000);
        that.wMonth = WORD(day / 100 % 100);
        that.wDay = WORD(day % 100);
        wchar_t text[80];
        return GetDateFormatEx(L"en-US", 0, &that, that.wYear == now.wYear ? L"dddd, MMMM d" : L"dddd, MMMM d, yyyy", text, 80, nullptr) ? text : L"Earlier";
    }

    std::vector<Clip *> selected() const {
        std::vector<Clip *> those;
        for (const auto &clip : clips) if (clip->on) those.push_back(clip.get());
        return those;
    }
    void selectAll(bool on) { for (const auto &clip : clips) clip->on = on && (!clip->read || clip->good); }

    /** New ones are selected, because they come here to be exported. */
    void add(const std::vector<fs::path> &files) {
        std::vector<Clip *> fresh;
        for (const fs::path &file : files) {
            if (_wcsicmp(file.extension().c_str(), L".ucraw") != 0) continue;
            const auto known = std::find_if(clips.begin(), clips.end(), [&](const auto &clip) { return _wcsicmp(clip->file.c_str(), file.c_str()) == 0; });
            if (known != clips.end()) {
                (*known)->on = true;
                continue;
            }
            auto clip = std::make_unique<Clip>();
            clip->file = file;
            clip->taken = takenAt(file);
            clip->on = true;
            fresh.push_back(clip.get());
            clips.push_back(std::move(clip));
        }
        if (fresh.empty() && !files.empty() && selected().empty()) message = {L"Only UCRAW clips can be added.", L"", nullptr};
        std::stable_sort(clips.begin(), clips.end(), [](const auto &a, const auto &b) { return a->taken != b->taken ? a->taken > b->taken : a->file.filename() < b->file.filename(); });
        queue = false;
        {
            const std::lock_guard hold(lock);
            unread.insert(unread.end(), fresh.begin(), fresh.end());
        }
        more.notify_all();
    }

    /** Looks at the clips one after the other. */
    void read() {
        std::unique_lock hold(lock);
        while (true) {
            more.wait(hold, [&] { return over || !unread.empty(); });
            if (over) return;
            Clip *const clip = unread.front();
            unread.pop_front();
            hold.unlock();
            auto seen = std::make_unique<Glimpse>();
            try {
                *seen = glimpse(clip->file);
            } catch (const std::exception &) { seen.reset(); }
            PostMessageW(window, READ, WPARAM(clip), LPARAM(seen.release()));
            hold.lock();
        }
    }

    void choose() {
        std::vector<wchar_t> names(1 << 16);
        OPENFILENAMEW ask{};
        ask.lStructSize = sizeof ask;
        ask.hwndOwner = window;
        ask.lpstrFilter = L"UCRAW clips\0*.ucraw\0";
        ask.lpstrFile = names.data();
        ask.nMaxFile = DWORD(names.size());
        ask.Flags = OFN_EXPLORER | OFN_ALLOWMULTISELECT | OFN_FILEMUSTEXIST | OFN_NOCHANGEDIR | OFN_HIDEREADONLY;
        if (!GetOpenFileNameW(&ask)) return;
        // One whole path, or a folder and then the names in it.
        const fs::path first = names.data();
        const wchar_t *next = names.data() + first.native().size() + 1;
        std::vector<fs::path> files;
        if (!*next) files.push_back(first);
        for (; *next; next += wcslen(next) + 1) files.push_back(first / next);
        add(files);
    }

    void openWeb(const wchar_t *place) { ShellExecuteW(window, L"open", place, nullptr, nullptr, SW_SHOWNORMAL); }

    /** Shows what is selected as folders on a drive, for editors. */
    void openAsDrive() {
        if (!Drive::installed()) {
            message = {L"With WinFsp, a free driver for Windows, editors can open clips without an export.", L"Get WinFsp", [this] { openWeb(L"https://winfsp.dev/rel/"); }};
            return;
        }
        std::wstring problem;
        try {
            if (!drive) drive = std::make_unique<Drive>();
            for (Clip *clip : selected()) {
                if (clip->onDrive) continue;
                try {
                    drive->add(clip->file);
                    clip->onDrive = true;
                } catch (const std::exception &e) { problem = clip->file.filename().wstring() + L" " + wide(e.what()); }
            }
        } catch (const std::exception &e) { problem = wide(e.what()); }
        if (problem.empty()) {
            message = {L"Editors can open the clips from drive " + drive->letter + L" as CinemaDNG, until this window is closed.", L"Show", [this] { openWeb((drive->letter + L"\\").c_str()); }};
            selectAll(false);
        } else message = {problem, L"", nullptr};
    }

    void clipCell(Clip &clip, Box place) {
        const std::string id = "clip " + text(clip.file);
        clip.there.go(1, SMOOTH);
        const float there = live(clip.there), before = c.alpha;
        clip.chosen.go(clip.on ? 1 : 0, SNAPPY);
        const float chosen = live(clip.chosen);
        c.alpha *= there;
        constexpr float corner = 14; // as on the phone
        c.fill(place, corner, faded(FAINT, 0.12f));
        if (const float seen = pictureOf(clip); seen > 0) c.image(clip.picture.Get(), place, corner, seen);
        if (clip.read && !clip.good) c.icon(WARNING, place.moved(0, -8).middle(24, 24), FAINT);
        const Box foot{place.x, place.bottom() - 34.3f, place.w, 34.3f};
        c.shade(foot, faded(BODY, 0), faded(BODY, 0.7f), place, corner);
        const float length = clip.length.empty() ? 0 : c.measure(clip.length, Style::NARROW).w, y = foot.y + 16;
        c.text(c.shortened(clip.format, Style::NARROW, place.w - 20 - length), Style::NARROW, place.x + 6, y, ENGRAVED);
        if (length) c.text(clip.length, Style::NARROW, place.right() - 6 - length, y, ENGRAVED);
        if (chosen > 0) c.fill(place, corner, faded(ENGRAVED, 0.25f * std::min(chosen, 1.0f)));
        if (const float marks = springs["marks"].value; marks > 0) {
            const Box mark{place.right() - 30, place.y + 6, 24, 24};
            const float size = 24 * (0.6f + 0.4f * chosen);
            c.circle(mark, faded(BAND, marks));
            c.circle(mark.middle(size, size), faded(HAND, marks * std::clamp(chosen, 0.0f, 1.0f)));
            c.icon(CHECK, mark.middle(size * 0.75f, size * 0.75f), faded(BODY, marks * std::clamp(chosen, 0.0f, 1.0f)));
        }
        const Touched &t = touch(id);
        c.fill(place.inset(2), corner - 2, faded(ENGRAVED, std::max(t.light.value, 0.18f * t.swell.value)));
        c.alpha = before;
        keys.push_back({id, clip.file.filename().wstring() + L", " + clip.format + (clip.length.empty() ? L"" : L", " + clip.length), place, ROLE_SYSTEM_CHECKBUTTON, [&clip] { clip.on = !clip.on; }, true, clip.on, false, "clips"});
    }

    /** How much of it there is. */
    float pictureOf(Clip &clip) {
        if (clip.glimpse.pixels.empty()) return 0;
        if (std::exchange(clip.life, c.life) != c.life) clip.picture = c.bitmap(clip.glimpse.pixels, UINT(clip.glimpse.width), UINT(clip.glimpse.height));
        clip.seen.go(1, SMOOTH);
        return clip.picture ? live(clip.seen) : 0;
    }

    void gallery() {
        const Box room = c.room();
        const auto those = selected();
        const float from = scrolled("clips", gridHeight - room.h);
        there("marks", !those.empty());
        c.onGlass(1, [&] {
            constexpr float gap = 4; // as on the phone, also at the sides
            const int columns = std::max(int((room.w - gap) / (150 + gap)), 1);
            const float cell = (room.w - gap * float(columns + 1)) / float(columns), line = c.measure(L"T", Style::VALUE).h;
            float y = HEADER - from;
            for (size_t i = 0; i < clips.size();) {
                const uint64_t day = clips[i]->taken / 1000000;
                c.text(dayName(day), Style::VALUE, EDGE, y + 16, ENGRAVED);
                y += 16 + line + 4 + gap;
                std::vector<float> ends(size_t(columns), y);
                for (; i < clips.size() && clips[i]->taken / 1000000 == day; i++) {
                    // Each keeps its shape and goes where the most room is.
                    const auto end = std::min_element(ends.begin(), ends.end());
                    const Box place{gap + float(end - ends.begin()) * (cell + gap), *end, cell, cell * clips[i]->tall()};
                    *end = place.bottom() + gap;
                    if (place.bottom() > 0 && place.y < room.h) clipCell(*clips[i], place);
                    // Only the keyboard gets there, and brings it into view.
                    else keys.push_back({"clip " + text(clips[i]->file), clips[i]->file.filename().wstring(), place, ROLE_SYSTEM_CHECKBUTTON, [clip = clips[i].get()] { clip->on = !clip->on; }, true, clips[i]->on, false, "clips"});
                }
                y = *std::max_element(ends.begin(), ends.end());
            }
            gridHeight = y + from + 96;
            if (const float empty = there("no clips", clips.empty()); empty > 0) c.appearing(empty, [&] {
                c.textIn({0, room.h / 2 - 24, room.w, 24}, L"No clips yet", Style::BODY, ENGRAVED);
                c.textIn({0, room.h / 2, room.w, 24}, L"Drop UCRAW clips here", Style::LABEL, FAINT);
            });
            shadeHeader();
        });
        if (clips.empty()) spoken("no clips", L"No clips yet. Drop UCRAW clips here.", {0, room.h / 2 - 24, room.w, 48});

        heading(those.empty() ? L"Clips" : std::to_wstring(those.size()) + L" selected");
        const float right = room.w - EDGE, none = there("none", those.empty()), some = there("some", !those.empty());
        glassKey("exports", queueName(), right - 2 * 58, 16, there("exports", !tasks.empty() && those.empty()), [this] { queue = true; });
        roundKey("add", ADD, L"Add clips", right - 48 - 58, 16, 1, true, [this] { choose(); });
        roundKey("about", INFO, L"About", right - 48, 16, none, true, [this] { informing = true; });
        roundKey("clear", CLOSE, L"Clear selection", right - 48, 16, some, true, [this] { selectAll(false); });
        const bool usable = std::none_of(those.begin(), those.end(), [](const Clip *clip) { return clip->read && !clip->good; });
        roundKey("drive", EDITOR, L"Open in an editor", room.w / 2 - 60, room.h - 76, some, usable, [this] { openAsDrive(); });
        roundKey("export", EXPORT, L"Export", room.w / 2 + 12, room.h - 76, some, usable, [this] { exporting = true; });
    }

    // endregion
    // region The export menu

    /** A name and what there is to choose, on as many lines as that needs, ending at the right. Returns how high it is. */
    float choices(const std::string &id, const std::wstring &name, const std::vector<std::wstring> &all, int chosen, Box place, std::function<void(int)> select) {
        const float side = 9, line = 34;
        const Box named{place.x + 20, place.y, c.measure(name, Style::FORMAT).w, line};
        const float from = named.right(), to = place.right() - 20 + side;
        c.text(name, Style::FORMAT, named.x, named.middleY() - c.measure(name, Style::FORMAT).h / 2, ENGRAVED);
        std::vector<Box> cells;
        float y = place.y;
        for (size_t i = 0; i < all.size();) {
            float x = 0;
            const size_t first = i;
            for (; i < all.size(); i++) {
                const float w = std::max(c.measure(all[i], Style::CHOICE).w + 2 * side, 38.0f);
                if (i > first && x + w > to - from) break;
                cells.push_back({x, y, w, line});
                x += w;
            }
            for (size_t k = first; k < i; k++) cells[k].x += to - x;
            y += line;
        }
        Drop &drop = drops[id];
        drop.places.clear();
        for (const Box &cell : cells) drop.places.push_back(cell.inset(2).moved(-from, -place.y));
        drop.row = {from, place.y, to - from, y - place.y};
        drop.select = select;
        moving |= drop.step(chosen, dt);
        const Box lies = drop.place();
        const float lifted = drop.up.value;
        c.fill(lies, PILL, faded(ENGRAVED, 0.15f * std::clamp(1 - lifted, 0.0f, 1.0f)));
        c.liquid(drop.row, lies, lifted, [&] {
            for (size_t i = 0; i < all.size(); i++) c.textIn(cells[i], all[i], Style::CHOICE, mixed(FAINT, HAND, drop.lights[i].value));
        });
        for (size_t i = 0; i < all.size(); i++) {
            const std::string cell = id + " " + std::to_string(i);
            const Touched &t = touch(cell);
            if (int(i) != chosen || byKeyboard) c.fill(cells[i].inset(2), PILL, faded(ENGRAVED, t.light.value));
            keys.push_back({cell, name + L" " + all[i], cells[i], ROLE_SYSTEM_RADIOBUTTON, [select, i] { select(int(i)); }, true, int(i) == chosen, false, id});
        }
        return y - place.y + 10;
    }

    /** What the codecs are called, and for ProRes its kinds, from small to large. */
    struct Kind { std::wstring codec, quality; const Codec *is; };
    static const std::vector<Kind> &kinds() {
        static const std::vector<Kind> all = [] {
            std::vector<Kind> those;
            for (const wchar_t *kind : {L"LT", L"422", L"HQ", L"4444"}) for (const Codec &codec : CODECS) {
                const std::wstring name = wide(codec.name);
                if (name.starts_with(L"ProRes") && name.substr(name.rfind(L' ') + 1) == kind) those.push_back({L"ProRes", kind, &codec});
            }
            for (const Codec &codec : CODECS) if (!std::string(codec.name).starts_with("ProRes")) those.push_back({wide(codec.name), L"", &codec});
            return those;
        }();
        return all;
    }
    static const Kind &kindOf(const Codec *codec) { return *std::find_if(kinds().begin(), kinds().end(), [&](const Kind &kind) { return kind.is == codec; }); }
    /** Without the name of its colours. */
    static std::wstring curveName(const Log &log) {
        const std::wstring name = wide(log.name);
        return name.substr(0, name.find(L" / "));
    }

    /** From the bottom right, over a darker picture. [draws] gets where it is. */
    template <class F> void sheet(const std::string &name, bool open, float height, std::function<void()> close, F &&draws) {
        Spring &rises = springs[name];
        rises.go(open ? 1 : 0, open ? SMOOTH : AWAY);
        const float there = live(rises);
        if (there <= 0) return;
        const Box room = c.room();
        c.fill(room, faded(BAND, BAND.a * seen(there)));
        const size_t below = keys.size();
        if (open) cover(close);
        const float w = std::min(room.w - 16, 408.0f);
        const Box slab{room.w - 8 - w, room.h - 8 - height + (1 - there) * (height + 8), w, height};
        c.fill(slab, 28, SLAB);
        keys.push_back({"sheet", L"", slab, 0, nullptr, true, false, false, ""}); // a click on it does nothing
        draws(slab);
        if (!open) keys.erase(keys.begin() + ptrdiff_t(below), keys.end());
    }

    void exportMenu() {
        const Kind &kind = kindOf(wanted.codec);
        std::vector<std::wstring> codecs, qualities, curves;
        for (const Kind &one : kinds()) {
            if (codecs.empty() || codecs.back() != one.codec) codecs.push_back(one.codec);
            if (!one.quality.empty()) qualities.push_back(one.quality);
        }
        for (const Log &log : LOGS) curves.push_back(curveName(log));
        Spring &has = springs["quality"];
        has.go(kind.quality.empty() ? 0 : 1, SMOOTH);
        const float quality = live(has);
        if (springs["export menu"].value <= 0 && !exporting) drops.clear(), pulled = nullptr;
        static float content = 0; // as high as it was in the picture before, which is enough while nothing breaks its lines anew
        sheet("export menu", exporting, 12 + content + 68, [this] { exporting = false; }, [&](Box slab) {
            float y = slab.y + 12;
            const auto place = [&] { return Box{slab.x, y, slab.w, 0}; };
            y += choices("codec", L"Codec", codecs, int(std::find(codecs.begin(), codecs.end(), kind.codec) - codecs.begin()), place(), [this, codecs](int i) {
                if (kindOf(wanted.codec).codec == codecs[size_t(i)]) return;
                // The best one of the usual kinds, and not the one that also has all colours.
                wanted.codec = i == 0 ? &CODECS[0] : std::find_if(kinds().begin(), kinds().end(), [&](const Kind &one) { return one.codec == codecs[size_t(i)]; })->is;
            });
            if (quality > 0) {
                static int last = 2;
                if (!kind.quality.empty()) last = int(std::find(qualities.begin(), qualities.end(), kind.quality) - qualities.begin());
                const float before = std::exchange(c.alpha, c.alpha * quality * quality);
                const size_t below = keys.size();
                y += quality * choices("quality", L"Quality", qualities, last, place(), [this](int i) { wanted.codec = kinds()[size_t(i)].is; });
                c.alpha = before;
                if (kind.quality.empty()) keys.resize(below); // it is on its way out
            }
            y += choices("curve", L"Curve", curves, int(wanted.log - LOGS), place(), [this](int i) { wanted.log = &LOGS[i]; });
            y += choices("denoise", L"Denoise", {L"0", L"1", L"2", L"3"}, wanted.denoise, place(), [this](int i) { wanted.denoise = i; });
            if (std::abs(content - (y - slab.y - 12)) > 0.01f) content = y - slab.y - 12, moving = true;

            const size_t count = selected().size();
            const Box foot{slab.x, slab.bottom() - 68, slab.w, 64}, go{foot.x + 8, foot.y + 8, foot.w - 56, 48};
            const std::wstring words = count == 1 ? L"Export" : L"Export " + std::to_wstring(count) + L" clips";
            const Touched &t = touch("start");
            c.fill(go, PILL, mixed(ENGRAVED, FAINT, std::clamp(t.swell.value, 0.0f, 1.0f) * 0.5f + t.light.value * 2));
            c.textIn(go, words, Style::VALUE, BODY);
            keys.push_back({"start", words, go, ROLE_SYSTEM_PUSHBUTTON, [this] { start(); }, count > 0, false, false, ""});
            plainKey("close menu", CLOSE_SMALL, L"Close", {go.right(), go.y, 48, 48}, 20, [this] { exporting = false; });
        });
    }

    // endregion
    // region Exports

    static bool finished(const Task &task) { return task.phase != Phase::WAITING && task.phase != Phase::RUNNING; }

    std::wstring queueName() const {
        for (const auto &task : tasks) if (task->phase == Phase::RUNNING) return L"Exporting " + std::to_wstring(task->percent) + L" %";
        return L"Exports";
    }

    static std::wstring duration(int s) {
        wchar_t text[64];
        if (s >= 3600) swprintf(text, 64, L"%d h %d min", s / 3600, s / 60 % 60);
        else if (s >= 600) swprintf(text, 64, L"%d min", s / 60);
        else if (s >= 60) swprintf(text, 64, L"%d min %02d s", s / 60, s % 60);
        else swprintf(text, 64, L"%d s", s);
        return text;
    }

    void queueUp(Clip *clip, const Wanted &how) {
        tasks.push_back(std::make_unique<Task>());
        tasks.back()->clip = clip;
        tasks.back()->wanted = how;
        convertNext();
    }

    void start() {
        for (Clip *clip : selected()) queueUp(clip, wanted);
        selectAll(false);
        exporting = false;
        queue = true;
    }

    /** One after the other, because each has the graphics card and all of ffmpeg's threads to itself. */
    void convertNext() {
        if (work.joinable()) return;
        const auto next = std::find_if(tasks.begin(), tasks.end(), [](const auto &task) { return task->phase == Phase::WAITING; });
        if (next == tasks.end()) return;
        (*next)->phase = Phase::RUNNING;
        stop = false;
        work = std::thread([this, file = (*next)->clip->file, how = (*next)->wanted] {
            using Clock = std::chrono::steady_clock;
            std::optional<Clock::time_point> since; // the first picture, because starting takes its own time
            size_t first = 0;
            int told = -1;
            const Result result = convert(file, how, [&](size_t done, size_t all) {
                if (!since) since = Clock::now(), first = done;
                const float took = std::chrono::duration<float>(Clock::now() - *since).count();
                const int percent = int(done * 100 / all), left = took > 2 && done > first ? int(std::lround(took * float(all - done) / float(done - first))) : -1;
                if (percent != told) PostMessageW(window, PROGRESS, WPARAM(told = percent), left);
                return !stop;
            });
            SendMessageW(window, FINISHED, 0, LPARAM(&result));
        });
    }

    Task *running() {
        for (const auto &task : tasks) if (task->phase == Phase::RUNNING) return task.get();
        return nullptr;
    }

    void cancel(Task &task) {
        if (task.phase == Phase::RUNNING) stop = true;
        task.phase = Phase::CANCELLED;
    }

    std::wstring settingsOf(const Wanted &how) {
        const Kind &kind = kindOf(how.codec);
        return kind.codec + (kind.quality.empty() ? L"" : L" " + kind.quality) + L", " + curveName(*how.log) + (how.denoise ? L", Denoise " + std::to_wstring(how.denoise) : L"");
    }

    /** One export, and how high it is. */
    float exportRow(Task &task, float y) {
        const Box room = c.room();
        const std::string id = "task " + std::to_string(uintptr_t(&task));
        const std::wstring name = task.clip->file.stem().wstring();
        const bool again = finished(task);
        const float high = std::min(96 * task.clip->tall(), 96.0f), wide = high / task.clip->tall();
        const Box picture{EDGE + (96 - wide) / 2, y + 12, wide, high}, button{room.w - 44, y + 12, 44, 44};
        const float x = EDGE + 96 + 12, w = button.x - 12 - x;
        task.there.go(1, SMOOTH);
        const float before = std::exchange(c.alpha, c.alpha * live(task.there));
        c.fill(picture, 10, faded(FAINT, 0.12f));
        if (const float seen = pictureOf(*task.clip); seen > 0) c.image(task.clip->picture.Get(), picture, 10, seen);
        float at = y + 12;
        const auto write = [&](const std::wstring &words, Style style, Colour colour, float shift = 0) {
            const float high = c.measure(words, style, w - shift).h;
            c.text(words, style, x + shift, at, colour, w - shift);
            at += high + 4;
        };
        write(c.shortened(name, Style::FORMAT, w), Style::FORMAT, ENGRAVED);
        write(settingsOf(task.wanted), Style::LABEL, FAINT);
        std::wstring state;
        switch (task.phase) {
            case Phase::WAITING: write(state = L"Waiting", Style::BODY, ENGRAVED); break;
            case Phase::CANCELLED: write(state = L"Cancelled", Style::BODY, ENGRAVED); break;
            case Phase::RUNNING: {
                write(state = std::to_wstring(task.percent) + L" %" + (task.left >= 0 ? L", " + duration(task.left) + L" left" : L""), Style::BODY, ENGRAVED);
                task.done.go(float(task.percent) / 100, {0.6f});
                const Box bar{x, at, w, 4};
                c.fill(bar, 2, faded(FAINT, 0.35f));
                c.fill({bar.x, bar.y, std::max(bar.w * std::min(live(task.done), 1.0f), 4.0f), 4}, 2, ENGRAVED);
                at += 8;
                break;
            }
            case Phase::DONE: write(state = L"Saved as " + task.result, Style::LABEL, ENGRAVED); break;
            case Phase::FAILED:
                c.icon(WARNING, {x, at, 20, 20}, ENGRAVED);
                write(state = task.result, Style::BODY, ENGRAVED, 28);
                break;
        }
        plainKey(id, again ? REPEAT : CLOSE_SMALL, (again ? L"Export " : L"Cancel the export of ") + name + (again ? L" again" : L""), button, 24, [this, &task] {
            if (finished(task)) queueUp(task.clip, task.wanted);
            else cancel(task);
        });
        c.alpha = before;
        spoken(id + " text", name + L", " + settingsOf(task.wanted) + L", " + state, {x, y + 12, w, at - y - 16});
        return std::max(at - 4, picture.bottom()) + 12 - y;
    }

    void exports() {
        const float visible = there("exports list", queue), there = seen(visible);
        if (there <= 0) return;
        const Box room = c.room();
        const float from = scrolled("exports", queueHeight - room.h);
        const size_t below = keys.size();
        if (queue) cover(nullptr);
        c.onGlass(there, [&] {
            float y = HEADER - from;
            for (const auto &task : tasks) y += exportRow(*task, y);
            queueHeight = y + from + 24;
            if (const float empty = this->there("no exports", tasks.empty()); empty > 0) c.appearing(empty, [&] { c.textIn(room, L"No exports", Style::BODY, ENGRAVED); });
            shadeHeader();
        });
        const float before = std::exchange(c.alpha, there);
        const Canvas::Size size = c.measure(L"Exports", Style::TITLE);
        c.text(L"Exports", Style::TITLE, EDGE, 40 - size.h / 2, ENGRAVED);
        spoken("exports title", L"Exports", {EDGE, 16, size.w, 48});
        c.alpha = before;
        const float right = room.w - EDGE;
        glassKey("clear finished", L"Clear finished", right - 58, 16, visible * this->there("finished", std::any_of(tasks.begin(), tasks.end(), [](const auto &task) { return finished(*task); })), [this] {
            std::erase_if(tasks, [](const auto &task) { return finished(*task); });
            shown.clear(); // their keys go with them
        });
        roundKey("close exports", CLOSE, L"Close", right - 48, 16, visible, true, [this] { queue = false; });
        if (!queue) keys.erase(keys.begin() + ptrdiff_t(below), keys.end());
    }

    // endregion
    // region What lies above everything

    void about() {
        struct Fact { const wchar_t *name, *text, *shown, *link; };
        static constexpr Fact FACTS[] = {
            {L"Dense", L"Read with code of Cinematic RAW Studio by matthew777777, Apache License 2.0", L"github.com/matthew777777/CinematicRAWStudio-Spec", CREDITS_LINK},
            {L"Drive", L"WinFsp - Windows File System Proxy, Copyright (C) Bill Zissimopoulos", L"github.com/winfsp/winfsp", L"https://github.com/winfsp/winfsp"},
        };
        const float named = 48, w = std::min(c.room().w - 16, 408.0f) - 40 - named;
        float height = 20 + 48;
        for (const Fact &fact : FACTS) height += c.measure(fact.text, Style::BODY, w).h + 4 + c.measure(fact.shown, Style::LABEL).h + 16;
        sheet("about sheet", informing, height, [this] { informing = false; }, [&](Box slab) {
            c.text(L"UCRAW converter", Style::VALUE, slab.x + 20, slab.y + 24 - c.measure(L"U", Style::VALUE).h / 2 + 4, ENGRAVED);
            plainKey("close about", CLOSE_SMALL, L"Close", {slab.right() - 52, slab.y + 4, 48, 48}, 20, [this] { informing = false; });
            float y = slab.y + 56;
            for (const Fact &fact : FACTS) {
                const float high = c.measure(fact.text, Style::BODY, w).h, low = c.measure(fact.shown, Style::LABEL).h;
                const Box link{slab.x + 20 + named, y + high + 4, c.measure(fact.shown, Style::LABEL).w, low};
                c.text(fact.name, Style::FORMAT, slab.x + 20, y, ENGRAVED);
                c.text(fact.text, Style::BODY, slab.x + 20 + named, y, FAINT, w);
                spoken("fact " + text(fact.name), fact.text, {slab.x + 20 + named, y, w, high});
                const std::string id = "link " + text(fact.name);
                const Touched &t = touch(id);
                c.fill(link.inset(-5), PILL, faded(ENGRAVED, t.light.value));
                c.text(fact.shown, Style::LABEL, link.x, link.y, HAND);
                keys.push_back({id, fact.shown, link.inset(-5), ROLE_SYSTEM_LINK, [this, &fact] { openWeb(fact.link); }, true, false, false, ""});
                y += high + 4 + low + 16;
            }
        });
    }

    void messages() {
        static Message last;
        if (!message.text.empty()) last = message;
        const float visible = there("message", !message.text.empty());
        if (visible <= 0) return;
        const Box room = c.room();
        const float action = last.action.empty() ? 0 : c.measure(last.action, Style::FORMAT).w + 24;
        const Canvas::Size size = c.measure(last.text, Style::BODY, std::min(room.w - 32, 600.0f) - 12 - 48 - action);
        const float w = 12 + size.w + action + 48, h = std::max(size.h + 16, 48.0f);
        const Box plate{(room.w - w) / 2, HEADER, w, h};
        const float before = std::exchange(c.alpha, std::clamp(visible, 0.0f, 1.0f));
        c.fill(plate, 16, ENGRAVED);
        c.text(last.text, Style::BODY, plate.x + 12, plate.middleY() - size.h / 2, BODY, size.w + 1);
        if (!message.text.empty()) {
            keys.push_back({"message", last.text, plate, ROLE_SYSTEM_ALERT, nullptr, false, false, false, ""});
            if (action) {
                const Box does{plate.x + 12 + size.w, plate.y, action, h};
                c.fill(does.inset(6), PILL, faded(BODY, 0.1f + touch("message action").light.value));
                keys.push_back({"message action", last.action, does, ROLE_SYSTEM_PUSHBUTTON, last.act, true, false, false, ""});
            }
            keys.push_back({"dismiss", L"Dismiss message", {plate.right() - 48, plate.middleY() - 24, 48, 48}, ROLE_SYSTEM_PUSHBUTTON, [this] { message = {}; }, true, false, true, ""});
        }
        if (action) c.textIn({plate.x + 12 + size.w, plate.y, action, h}, last.action, Style::FORMAT, BODY);
        c.icon(CLOSE_SMALL, Box{plate.right() - 48, plate.middleY() - 24, 48, 48}.middle(20, 20), BODY);
        c.alpha = before;
    }

    /** What a key with only an icon does. */
    void tip() {
        static Box at;
        static std::wstring words;
        const auto key = std::find_if(keys.begin(), keys.end(), [&](const Key &one) { return one.id == tipped && one.tip; });
        const bool visible = key != keys.end() && hovered == tipped && pressed.empty();
        if (visible) at = key->place, words = key->name;
        const float there = this->there("tip", visible);
        if (there <= 0) return;
        const Box room = c.room();
        const Canvas::Size size = c.measure(words, Style::NARROW);
        const float w = size.w + 20, h = size.h + 12;
        const Box plate{std::clamp(at.middleX() - w / 2, 8.0f, std::max(room.w - 8 - w, 8.0f)), at.y > room.h / 2 ? at.y - 8 - h : at.bottom() + 8, w, h};
        c.appearing(there, [&] {
            c.fill(plate, PILL, SLAB);
            c.textIn(plate, words, Style::NARROW, ENGRAVED);
        });
    }

    // endregion
    // region The mouse and the keyboard

    /** Where a list stands that is so much higher than the window. */
    float scrolled(const std::string &name, float beyond) {
        Spring &s = springs["scroll " + name];
        s.close = 0.05f;
        if (s.goal > std::max(beyond, 0.0f)) s.go(std::max(beyond, 0.0f), s.swing);
        return live(s);
    }
    void scroll(float by) {
        if (exporting || informing) return;
        Spring &s = springs[queue ? "scroll exports" : "scroll clips"];
        s.go(std::clamp(s.goal + by, 0.0f, std::max((queue ? queueHeight : gridHeight) - c.room().h, 0.0f)), {0.25f});
    }

    /** The topmost thing at this place. */
    const Key *at(float x, float y) const {
        for (auto key = shown.rbegin(); key != shown.rend(); key++) if (key->role != ROLE_SYSTEM_STATICTEXT && key->place.has(x, y)) return &*key;
        return nullptr;
    }
    const Key *find(const std::string &id) const {
        const auto key = std::find_if(shown.begin(), shown.end(), [&](const Key &one) { return one.id == id; });
        return key == shown.end() ? nullptr : &*key;
    }
    void act(const std::string &id) {
        const Key *const key = find(id);
        if (!key || !key->enabled || !key->act) return;
        const auto does = key->act; // it may change the keys
        if (id != "message action") message = {}; // it was read, and would only be in the way
        does();
        redraw();
    }

    void hover(const std::string &id) {
        if (hovered == id) return;
        hovered = id;
        tipped.clear();
        SetTimer(window, 1, 600, nullptr);
        redraw();
    }

    void down(float x, float y) {
        byKeyboard = false;
        c.fingerX = pressX = x;
        c.fingerY = pressY = y;
        dragged = false;
        const Key *const key = at(x, y);
        pressed = key && key->enabled ? key->id : "";
        if (key && key->enabled) touches[key->id].swell.go(1, TOUCH), touches[key->id].back = true;
        pulled = nullptr;
        if (key && drops.count(key->group)) {
            pulled = &drops[key->group];
            if (pulled->takes(x, y)) pulled->press();
        }
        SetCapture(window);
        redraw();
    }
    void move(float x, float y) {
        mouseX = x, mouseY = y;
        if (!tracking) {
            TRACKMOUSEEVENT leaves{sizeof leaves, TME_LEAVE, window, 0};
            tracking = TrackMouseEvent(&leaves);
        }
        const Key *const key = at(x, y);
        hover(key ? key->id : "");
        if (GetCapture() != window) return;
        c.fingerX = x, c.fingerY = y;
        if (pulled && (dragged || std::abs(x - pressX) > 4)) dragged = true, pulled->drag(x, y);
        redraw();
    }
    void up(float x, float y) {
        const std::string was = std::exchange(pressed, "");
        Drop *const drop = std::exchange(pulled, nullptr);
        if (GetCapture() == window) ReleaseCapture();
        const Key *const key = at(x, y);
        if (drop && dragged) drop->release();
        else {
            if (drop) drop->leave();
            if (key && !was.empty() && key->id == was) act(was);
        }
        redraw();
    }

    void focusOn(const Key &key) {
        focused = key.id;
        byKeyboard = true;
        if (key.group == "clips" && (key.place.y < HEADER || key.place.bottom() > c.room().h - 96)) scroll(key.place.y < HEADER ? key.place.y - HEADER - 40 : key.place.bottom() - c.room().h + 96);
        NotifyWinEvent(EVENT_OBJECT_FOCUS, window, OBJID_CLIENT, LONG(&key - shown.data()) + 1);
        redraw();
    }
    static bool stops(const Key &key) { return key.enabled && key.act && key.role; }

    /** To the next key, or the one before, with a group as one. */
    void tab(bool back) {
        const int count = int(shown.size());
        const Key *const now = find(focused);
        const int from = now ? int(now - shown.data()) : back ? count : -1;
        for (int i = 1; i <= count; i++) {
            const Key &key = shown[size_t(((from + (back ? -i : i)) % count + count) % count)];
            if (!stops(key) || (now && !key.group.empty() && key.group == now->group)) continue;
            // Among choices to the one that is chosen.
            if (key.role == ROLE_SYSTEM_RADIOBUTTON) for (const Key &other : shown) if (other.group == key.group && other.on) return focusOn(other);
            return focusOn(key);
        }
    }
    /** To the nearest key in this direction. */
    void arrow(int dx, int dy) {
        const Key *const now = find(focused), *best = nullptr;
        if (!now) return tab(false);
        float least = INFINITY;
        for (const Key &key : shown) {
            const float x = key.place.middleX() - now->place.middleX(), y = key.place.middleY() - now->place.middleY(), along = x * float(dx) + y * float(dy), beside = std::abs(x * float(dy) + y * float(dx));
            if (stops(key) && along > 1 && along + 3 * beside < least) least = along + 3 * beside, best = &key;
        }
        if (best) focusOn(*best);
    }

    void escape() {
        if (exporting) exporting = false;
        else if (informing) informing = false;
        else if (queue) queue = false;
        else selectAll(false);
        redraw();
    }

    bool typed(WPARAM key) {
        const bool control = GetKeyState(VK_CONTROL) < 0, free = !exporting && !informing && !queue;
        switch (key) {
            case VK_TAB: tab(GetKeyState(VK_SHIFT) < 0); return true;
            case VK_LEFT: arrow(-1, 0); return true;
            case VK_RIGHT: arrow(1, 0); return true;
            case VK_UP: arrow(0, -1); return true;
            case VK_DOWN: arrow(0, 1); return true;
            case VK_SPACE: case VK_RETURN: act(focused); return true;
            case VK_ESCAPE: escape(); return true;
            case VK_PRIOR: case VK_NEXT: scroll((key == VK_NEXT ? 1.0f : -1.0f) * (c.room().h - HEADER - 40)); redraw(); return true;
            case VK_HOME: case VK_END: scroll(key == VK_END ? 1e6f : -1e6f); redraw(); return true;
            case 'A': if (control && free) selectAll(true), redraw(); return control;
            case 'O': if (control && free) choose(), redraw(); return control;
            default: return false;
        }
    }

    // endregion

    void redraw() { InvalidateRect(window, nullptr, FALSE); }

    void paint() {
        LARGE_INTEGER now, each;
        QueryPerformanceCounter(&now);
        QueryPerformanceFrequency(&each);
        // After a rest everything starts as if the last picture had just been shown.
        dt = moving ? std::clamp(float(now.QuadPart - before) / float(each.QuadPart), 0.001f, 1 / 20.0f) : 1 / 60.0f;
        before = now.QuadPart;
        moving = false;
        picture++;
        if (!c.begin()) return;
        keys.clear();
        // What is covered completely needs no work.
        if (springs["exports list"].value < 1 || !queue) gallery();
        exports();
        exportMenu();
        about();
        messages();
        tip();
        if (!c.end()) moving = true;
        shown.swap(keys);
        tell();
        if (!focused.empty() && !find(focused)) focused.clear();
        if (moving) redraw();
    }

    // region For screen readers

    /** What is new since the last picture, which is in [keys] now. */
    void tell() {
        if (!voice) return;
        if (!std::equal(shown.begin(), shown.end(), keys.begin(), keys.end(), [](const Key &a, const Key &b) { return a.id == b.id; })) NotifyWinEvent(EVENT_OBJECT_REORDER, window, OBJID_CLIENT, CHILDID_SELF);
        else for (size_t i = 0; i < shown.size(); i++) if (shown[i].on != keys[i].on) NotifyWinEvent(EVENT_OBJECT_STATECHANGE, window, OBJID_CLIENT, LONG(i) + 1);
        const auto alert = [](const std::vector<Key> &all) { return std::find_if(all.begin(), all.end(), [](const Key &key) { return key.role == ROLE_SYSTEM_ALERT; }); };
        if (const auto now = alert(shown); now != shown.end() && alert(keys) == keys.end()) NotifyWinEvent(EVENT_SYSTEM_ALERT, window, OBJID_CLIENT, LONG(now - shown.begin()) + 1);
    }

    /** Everything in [shown] as the children of one thing. */
    class Voice : public IAccessible {
        Window &w;
        ULONG count = 1;
        const Key *key(const VARIANT &child) const { return child.vt == VT_I4 && child.lVal > 0 && child.lVal <= LONG(w.shown.size()) ? &w.shown[size_t(child.lVal - 1)] : nullptr; }
        static HRESULT none(VARIANT *to) { return to->vt = VT_EMPTY, S_FALSE; }
        static HRESULT number(VARIANT *to, LONG n) { return to->vt = VT_I4, to->lVal = n, S_OK; }
        static HRESULT words(BSTR *to, const std::wstring &text) { return *to = text.empty() ? nullptr : SysAllocString(text.c_str()), text.empty() ? S_FALSE : S_OK; }
    public:
        explicit Voice(Window &of) : w(of) {}
        virtual ~Voice() = default;
        STDMETHODIMP QueryInterface(REFIID id, void **to) override {
            if (id != IID_IUnknown && id != IID_IDispatch && id != IID_IAccessible) return *to = nullptr, E_NOINTERFACE;
            *to = static_cast<IAccessible *>(this);
            AddRef();
            return S_OK;
        }
        STDMETHODIMP_(ULONG) AddRef() override { return ++count; }
        STDMETHODIMP_(ULONG) Release() override {
            const ULONG left = --count;
            if (!left) delete this;
            return left;
        }
        STDMETHODIMP GetTypeInfoCount(UINT *n) override { return *n = 0, S_OK; }
        STDMETHODIMP GetTypeInfo(UINT, LCID, ITypeInfo **) override { return E_NOTIMPL; }
        STDMETHODIMP GetIDsOfNames(REFIID, LPOLESTR *, UINT, LCID, DISPID *) override { return E_NOTIMPL; }
        STDMETHODIMP Invoke(DISPID, REFIID, LCID, WORD, DISPPARAMS *, VARIANT *, EXCEPINFO *, UINT *) override { return E_NOTIMPL; }
        STDMETHODIMP get_accParent(IDispatch **to) override { return AccessibleObjectFromWindow(w.window, DWORD(OBJID_WINDOW), IID_IDispatch, reinterpret_cast<void **>(to)); }
        STDMETHODIMP get_accChildCount(LONG *n) override { return *n = LONG(w.shown.size()), S_OK; }
        STDMETHODIMP get_accChild(VARIANT, IDispatch **to) override { return *to = nullptr, S_FALSE; }
        STDMETHODIMP get_accName(VARIANT child, BSTR *to) override { return words(to, key(child) ? key(child)->name : L"UCRAW converter"); }
        STDMETHODIMP get_accValue(VARIANT, BSTR *to) override { return words(to, L""); }
        STDMETHODIMP get_accDescription(VARIANT, BSTR *to) override { return words(to, L""); }
        STDMETHODIMP get_accRole(VARIANT child, VARIANT *to) override { return number(to, key(child) ? key(child)->role ? key(child)->role : ROLE_SYSTEM_GROUPING : ROLE_SYSTEM_CLIENT); }
        STDMETHODIMP get_accState(VARIANT child, VARIANT *to) override {
            const Key *const k = key(child);
            if (!k) return number(to, STATE_SYSTEM_FOCUSABLE);
            const bool can = stops(*k), written = k->role == ROLE_SYSTEM_STATICTEXT || k->role == ROLE_SYSTEM_ALERT;
            return number(to, (can ? STATE_SYSTEM_FOCUSABLE : written ? STATE_SYSTEM_READONLY : k->role ? STATE_SYSTEM_UNAVAILABLE : STATE_SYSTEM_INVISIBLE) | (k->on ? STATE_SYSTEM_CHECKED : 0) | (k->id == w.focused ? STATE_SYSTEM_FOCUSED : 0));
        }
        STDMETHODIMP get_accHelp(VARIANT, BSTR *to) override { return words(to, L""); }
        STDMETHODIMP get_accHelpTopic(BSTR *to, VARIANT, LONG *) override { return words(to, L""); }
        STDMETHODIMP get_accKeyboardShortcut(VARIANT, BSTR *to) override { return words(to, L""); }
        STDMETHODIMP get_accFocus(VARIANT *to) override { const Key *const k = w.find(w.focused); return k ? number(to, LONG(k - w.shown.data()) + 1) : none(to); }
        STDMETHODIMP get_accSelection(VARIANT *to) override { return none(to); }
        STDMETHODIMP get_accDefaultAction(VARIANT child, BSTR *to) override { return words(to, key(child) && stops(*key(child)) ? L"Press" : L""); }
        STDMETHODIMP accSelect(LONG how, VARIANT child) override {
            if (!key(child) || !(how & SELFLAG_TAKEFOCUS)) return S_FALSE;
            return w.focusOn(*key(child)), S_OK;
        }
        STDMETHODIMP accLocation(LONG *x, LONG *y, LONG *wide, LONG *high, VARIANT child) override {
            const Box b = key(child) ? key(child)->place : w.c.room();
            POINT corner{LONG(b.x * w.c.dp), LONG(b.y * w.c.dp)};
            ClientToScreen(w.window, &corner);
            return *x = corner.x, *y = corner.y, *wide = LONG(b.w * w.c.dp), *high = LONG(b.h * w.c.dp), S_OK;
        }
        STDMETHODIMP accNavigate(LONG, VARIANT, VARIANT *to) override { return none(to); }
        STDMETHODIMP accHitTest(LONG x, LONG y, VARIANT *to) override {
            POINT p{x, y};
            ScreenToClient(w.window, &p);
            const Key *const k = w.at(float(p.x) / w.c.dp, float(p.y) / w.c.dp);
            return number(to, k ? LONG(k - w.shown.data()) + 1 : CHILDID_SELF);
        }
        STDMETHODIMP accDoDefaultAction(VARIANT child) override {
            if (!key(child)) return S_FALSE;
            // Later, because what it opens may wait for the person.
            PostMessageW(w.window, ACT, 0, LPARAM(new std::string(key(child)->id)));
            return S_OK;
        }
        STDMETHODIMP put_accName(VARIANT, BSTR) override { return E_NOTIMPL; }
        STDMETHODIMP put_accValue(VARIANT, BSTR) override { return E_NOTIMPL; }
    };
    Voice *voice = nullptr;

    // endregion

    LRESULT answer(UINT what, WPARAM w, LPARAM l) {
        const auto x = [&] { return float(GET_X_LPARAM(l)) / c.dp; };
        const auto y = [&] { return float(GET_Y_LPARAM(l)) / c.dp; };
        switch (what) {
            case WM_PAINT: {
                PAINTSTRUCT area;
                BeginPaint(window, &area);
                EndPaint(window, &area);
                paint();
                return 0;
            }
            case WM_ERASEBKGND: return 1;
            case WM_SIZE: redraw(); return 0;
            case WM_DPICHANGED: {
                const RECT &to = *reinterpret_cast<RECT *>(l);
                SetWindowPos(window, nullptr, to.left, to.top, to.right - to.left, to.bottom - to.top, SWP_NOZORDER | SWP_NOACTIVATE);
                return 0;
            }
            case WM_GETMINMAXINFO: {
                const int dpi = int(GetDpiForWindow(window));
                reinterpret_cast<MINMAXINFO *>(l)->ptMinTrackSize = {MulDiv(460, dpi, 96), MulDiv(480, dpi, 96)};
                return 0;
            }
            case WM_LBUTTONDOWN: case WM_LBUTTONDBLCLK: down(x(), y()); return 0;
            case WM_LBUTTONUP: up(x(), y()); return 0;
            case WM_MOUSEMOVE: move(x(), y()); return 0;
            case WM_MOUSELEAVE: tracking = false; hover(""); return 0;
            case WM_CAPTURECHANGED:
                pressed.clear();
                if (pulled) std::exchange(pulled, nullptr)->leave();
                redraw();
                return 0;
            case WM_MOUSEWHEEL: scroll(-float(GET_WHEEL_DELTA_WPARAM(w)) / WHEEL_DELTA * 110); redraw(); return 0;
            case WM_TIMER: KillTimer(window, 1); tipped = hovered; redraw(); return 0;
            case WM_KEYDOWN: if (typed(w)) return 0; break;
            case WM_DROPFILES: {
                const HDROP drop = HDROP(w);
                std::vector<fs::path> files;
                for (UINT i = 0, count = DragQueryFileW(drop, UINT(-1), nullptr, 0); i < count; i++) {
                    std::wstring name(DragQueryFileW(drop, i, nullptr, 0) + 1, L'\0');
                    name.resize(DragQueryFileW(drop, i, name.data(), UINT(name.size())));
                    files.push_back(name);
                }
                DragFinish(drop);
                add(files);
                redraw();
                return 0;
            }
            case WM_GETOBJECT:
                if (LONG(l) != OBJID_CLIENT) break;
                if (!voice) voice = new Voice(*this);
                return LresultFromObject(IID_IAccessible, w, static_cast<IAccessible *>(voice));
            case ACT: act(*std::unique_ptr<std::string>(reinterpret_cast<std::string *>(l))); return 0;
            case READ: {
                Clip &clip = *reinterpret_cast<Clip *>(w);
                const std::unique_ptr<Glimpse> found(reinterpret_cast<Glimpse *>(l));
                clip.read = true;
                clip.good = bool(found);
                clip.format = found ? wide(found->format) : L"Can't be read";
                if (found) clip.length = timer(found->seconds), clip.glimpse = std::move(*found);
                else clip.on = false;
                redraw();
                return 0;
            }
            case PROGRESS:
                if (Task *const task = running()) task->percent = int(w), task->left = int(l);
                redraw();
                return 0;
            case FINISHED: {
                const auto &result = *reinterpret_cast<const Result *>(l);
                // A cancelled one is none that runs any more.
                if (Task *const task = running()) task->phase = result.good ? Phase::DONE : Phase::FAILED, task->result = wide(result.text);
                PostMessageW(window, NEXT, 0, 0);
                redraw();
                return 0;
            }
            case NEXT:
                work.join();
                convertNext();
                redraw();
                return 0;
            case WM_CLOSE:
                for (const auto &task : tasks) if (task->phase == Phase::WAITING) task->phase = Phase::CANCELLED;
                if (work.joinable()) {
                    // The worker may be waiting for this window to hear it.
                    stop = true;
                    ShowWindow(window, SW_HIDE);
                    for (MSG waiting; work.joinable() && GetMessageW(&waiting, nullptr, 0, 0) > 0;) DispatchMessageW(&waiting);
                }
                DestroyWindow(window);
                return 0;
            case WM_DESTROY: PostQuitMessage(0); return 0;
        }
        return DefWindowProcW(window, what, w, l);
    }

    static LRESULT CALLBACK hear(HWND window, UINT what, WPARAM w, LPARAM l) {
        if (what == WM_NCCREATE) {
            auto *const self = static_cast<Window *>(reinterpret_cast<CREATESTRUCTW *>(l)->lpCreateParams);
            self->window = window;
            SetWindowLongPtrW(window, GWLP_USERDATA, LONG_PTR(self));
        }
        auto *const self = reinterpret_cast<Window *>(GetWindowLongPtrW(window, GWLP_USERDATA));
        try {
            if (self) return self->answer(what, w, l);
        } catch (const std::exception &e) {
            SetWindowLongPtrW(window, GWLP_USERDATA, 0);
            MessageBoxW(window, wide(e.what()).c_str(), L"UCRAW converter", MB_ICONERROR);
            ExitProcess(1);
        }
        return DefWindowProcW(window, what, w, l);
    }

public:
    /** Until it is closed. */
    static int open(const std::vector<fs::path> &files, int how) {
        Window self;
        CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
        WNDCLASSEXW kind{};
        kind.cbSize = sizeof kind;
        kind.style = CS_HREDRAW | CS_VREDRAW;
        kind.lpfnWndProc = hear;
        kind.hInstance = GetModuleHandleW(nullptr);
        kind.lpszClassName = L"UcrawConverter";
        kind.hCursor = LoadCursorW(nullptr, IDC_ARROW);
        kind.hIcon = LoadIconW(kind.hInstance, MAKEINTRESOURCEW(ICON));
        kind.hIconSm = HICON(LoadImageW(kind.hInstance, MAKEINTRESOURCEW(ICON), IMAGE_ICON, GetSystemMetrics(SM_CXSMICON), GetSystemMetrics(SM_CYSMICON), 0));
        kind.hbrBackground = HBRUSH(GetStockObject(BLACK_BRUSH));
        RegisterClassExW(&kind);
        RECT size{0, 0, 1100, 720}, all;
        const UINT dpi = GetDpiForSystem();
        size.right = MulDiv(size.right, int(dpi), 96), size.bottom = MulDiv(size.bottom, int(dpi), 96);
        AdjustWindowRectExForDpi(&size, WS_OVERLAPPEDWINDOW, FALSE, 0, dpi);
        SystemParametersInfoW(SPI_GETWORKAREA, 0, &all, 0);
        if (!CreateWindowExW(0, kind.lpszClassName, L"UCRAW converter", WS_OVERLAPPEDWINDOW, CW_USEDEFAULT, CW_USEDEFAULT, std::min(size.right - size.left, all.right - all.left), std::min(size.bottom - size.top, all.bottom - all.top), nullptr, nullptr, kind.hInstance, &self)) return 1;
        const BOOL dark = TRUE;
        const COLORREF black = 0;
        DwmSetWindowAttribute(self.window, 20 /* DWMWA_USE_IMMERSIVE_DARK_MODE */, &dark, sizeof dark);
        DwmSetWindowAttribute(self.window, 35 /* DWMWA_CAPTION_COLOR, from Windows 11 on */, &black, sizeof black);
        try {
            self.c.start(self.window);
        } catch (const std::exception &e) {
            MessageBoxW(self.window, wide(e.what()).c_str(), L"UCRAW converter", MB_ICONERROR);
            return 1;
        }
        DragAcceptFiles(self.window, TRUE);
        self.add(files);
        self.reading = std::thread([&self] { self.read(); });
        ShowWindow(self.window, how);
        for (MSG next; GetMessageW(&next, nullptr, 0, 0) > 0;) DispatchMessageW(&next);
        {
            const std::lock_guard hold(self.lock);
            self.over = true;
        }
        self.more.notify_all();
        self.reading.join();
        return 0;
    }
};
