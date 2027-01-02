// What a frame's DNG header says about its colours, and the way from there to a log picture. The same as DngFacts.kt and RawColour.kt of the app.
#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <map>
#include <optional>
#include <stdexcept>
#include <vector>

using Three = std::array<double, 3>;

/** 3x3, row by row. */
struct Matrix {
    std::array<double, 9> m{};
    double operator()(int row, int column) const { return m[size_t(row * 3 + column)]; }
    Matrix operator*(const Matrix &o) const {
        Matrix r;
        for (int i = 0; i < 9; i++) for (int k = 0; k < 3; k++) r.m[size_t(i)] += (*this)(i / 3, k) * o(k, i % 3);
        return r;
    }
    Three operator*(const Three &v) const {
        Three r{};
        for (int i = 0; i < 9; i++) r[size_t(i / 3)] += m[size_t(i)] * v[size_t(i % 3)];
        return r;
    }
    Matrix inverse() const {
        const auto minor = [&](int r, int c) { return (*this)((r + 1) % 3, (c + 1) % 3) * (*this)((r + 2) % 3, (c + 2) % 3) - (*this)((r + 1) % 3, (c + 2) % 3) * (*this)((r + 2) % 3, (c + 1) % 3); };
        const double determinant = (*this)(0, 0) * minor(0, 0) + (*this)(0, 1) * minor(0, 1) + (*this)(0, 2) * minor(0, 2);
        Matrix r;
        for (int i = 0; i < 9; i++) r.m[size_t(i)] = minor(i % 3, i / 3) / determinant;
        return r;
    }
    /** Every row adds up to 1, so white stays white. */
    Matrix balanced() const {
        Matrix r;
        for (int i = 0; i < 9; i++) r.m[size_t(i)] = m[size_t(i)] / ((*this)(i / 3, 0) + (*this)(i / 3, 1) + (*this)(i / 3, 2));
        return r;
    }
    static Matrix diagonal(const Three &v) { return {{v[0], 0, 0, 0, v[1], 0, 0, 0, v[2]}}; }
    /** From colours with these primaries and D65 as white to XYZ. */
    static Matrix primaries(double rx, double ry, double gx, double gy, double bx, double by) {
        const Matrix p{{rx / ry, gx / gy, bx / by, 1, 1, 1, (1 - rx - ry) / ry, (1 - gx - gy) / gy, (1 - bx - by) / by}};
        return p * diagonal(p.inverse() * Three{0.3127 / 0.3290, 1, (1 - 0.3127 - 0.3290) / 0.3290});
    }
};

inline const Matrix BT2020{{0.6369580, 0.1446169, 0.1688810, 0.2627002, 0.6779981, 0.0593017, 0.0, 0.0280727, 1.0609851}};
inline const Matrix SRGB_TO_BT2020{{0.627404, 0.329283, 0.043313, 0.069097, 0.919540, 0.011362, 0.016391, 0.088013, 0.895595}};
inline const Matrix SRGB_TO_XYZ_D50{{0.4360747, 0.3850649, 0.1430804, 0.2225045, 0.7168786, 0.0606169, 0.0139322, 0.0971045, 0.7141733}};
inline const Matrix BRADFORD{{0.8951, 0.2664, -0.1614, -0.7502, 1.7135, 0.0367, 0.0389, -0.0685, 1.0296}};
inline constexpr Three D65{0.95047, 1.0, 1.08883};

/** One of the maker's measurements: from XYZ to sensor colours in a light. */
struct Light {
    double kelvin;
    Matrix fromXyz;
};

inline double kelvinOf(int illuminant) {
    switch (illuminant) {
        case 3: case 17: return 2850;
        case 24: return 3200;
        case 15: return 3450;
        case 2: case 14: return 4150;
        case 13: case 23: return 5000;
        case 10: case 19: case 21: return 6500;
        case 12: return 6430;
        case 11: case 22: return 7500;
        default: return 5500;
    }
}

/** What the header of a frame says. Throws when it isn't one of the app's. */
struct Facts {
    int width = 0, height = 0, fps = 0;
    int rotation = 0; // clockwise degrees that make the picture upright
    std::array<uint8_t, 4> pattern{};
    double black = 0, white = 0, lift = 1;
    std::optional<Three> neutral;   // what a grey surface looks like to the sensor
    std::optional<Matrix> forward;
    std::vector<Light> lights;
    std::optional<std::array<double, 2>> noise; // the variance of a value x between 0 and 1 is the first times x plus the second
    double exposure = NAN;          // how bright the picture was made, in stops from anywhere
    int mapWidth = 2, mapHeight = 2, sensorRows = 0, top = 0; // as in Look of developer.h
    std::vector<float> map = std::vector<float>(16, 1.0f);

    explicit Facts(const std::vector<uint8_t> &header) : data(header) {
        if (get<uint32_t>(0) != 0x002A4949) throw std::runtime_error("the header is damaged");
        directory(get<uint32_t>(4));
        width = int(one(256)); height = int(one(257)); fps = int(std::lround(one(51044)));
        const int way = int(one(274, 1));
        rotation = way == 6 ? 90 : way == 3 ? 180 : way == 8 ? 270 : 0;
        for (size_t i = 0; i < 4; i++) pattern[i] = get<uint8_t>(entry(33422).at + i);
        const auto blacks = numbers(50714);
        for (const double b : blacks) black += b / double(blacks.size());
        white = one(50717);
        lift = std::exp2(one(50730, 0));
        if (const auto n = numbers(50728); n.size() == 3) neutral = Three{n[0], n[1], n[2]};
        forward = matrix(50964);
        for (int i = 0; i < 2; i++) if (const auto colour = matrix(uint16_t(50721 + i))) {
            const auto camera = matrix(uint16_t(50723 + i));
            lights.push_back({kelvinOf(int(one(uint16_t(50778 + i)))), camera ? *camera * *colour : *colour});
        }
        if (const auto n = numbers(51041); n.size() == 2) noise = {n[0], n[1]};
        if (const double iso = one(34855, 0), time = one(33434, 0); iso > 0 && time > 0) exposure = std::log2(iso * time * lift);
        sensorRows = height;
        if (entries.count(51009)) gainMaps(entry(51009).at);
        if (width < 4 || height < 2 || fps < 1 || white <= black) throw std::runtime_error("the header is damaged");
    }

private:
    struct Entry { uint16_t type; uint32_t count; size_t at; };
    const std::vector<uint8_t> &data;
    std::map<uint16_t, Entry> entries;

    template <class T> T get(size_t at) const {
        if (at > data.size() || data.size() - at < sizeof(T)) throw std::runtime_error("the header is damaged");
        T value;
        memcpy(&value, &data[at], sizeof value);
        return value;
    }
    void directory(size_t at) {
        for (size_t i = 0, count = get<uint16_t>(at); i < count; i++) {
            const size_t place = at + 2 + i * 12;
            const auto type = get<uint16_t>(place + 2);
            const auto n = get<uint32_t>(place + 4);
            const size_t size = type == 3 ? 2 : type == 4 ? 4 : type == 5 || type == 10 || type == 12 ? 8 : 1;
            entries[get<uint16_t>(place)] = {type, n, size * n <= 4 ? place + 8 : get<uint32_t>(place + 8)};
            if (get<uint16_t>(place) == 34665) directory(get<uint32_t>(place + 8)); // exposure and ISO are in there
        }
    }
    const Entry &entry(uint16_t tag) const {
        const auto found = entries.find(tag);
        if (found == entries.end()) throw std::runtime_error("the header is incomplete");
        return found->second;
    }
    /** Empty when there are none. */
    std::vector<double> numbers(uint16_t tag) const {
        std::vector<double> all;
        const auto found = entries.find(tag);
        if (found == entries.end()) return all;
        const auto &[type, count, at] = found->second;
        for (uint32_t i = 0; i < std::min(count, 64u); i++) {
            all.push_back(type == 3 ? get<uint16_t>(at + i * 2) : type == 4 ? get<int32_t>(at + i * 4) : type == 12 ? get<double>(at + i * 8) : double(get<int32_t>(at + i * 8)) / get<int32_t>(at + i * 8 + 4));
        }
        return all;
    }
    double one(uint16_t tag) const { entry(tag); return numbers(tag).at(0); }
    double one(uint16_t tag, double otherwise) const { return entries.count(tag) ? one(tag) : otherwise; }
    std::optional<Matrix> matrix(uint16_t tag) const {
        const auto n = numbers(tag);
        if (n.size() != 9) return {};
        Matrix m;
        std::copy(n.begin(), n.end(), m.m.begin());
        return m;
    }

    /** The opposite of the function with this name in DngHeader.kt. Its numbers have their highest byte first. */
    void gainMaps(size_t at) {
        const auto whole = [&](size_t place) { return int(__builtin_bswap32(get<uint32_t>(place))); };
        const auto real = [&](size_t place) { const uint64_t v = __builtin_bswap64(get<uint64_t>(place)); double d; memcpy(&d, &v, 8); return d; };
        const auto start = [&](size_t place) { return at + 4 + place * (16 + size_t(whole(at + 16))) + 16; };
        const int rows = whole(start(0) + 32), columns = whole(start(0) + 36);
        if (rows < 2 || columns < 2 || rows > 256 || columns > 256) throw std::runtime_error("the lens shading is damaged");
        mapWidth = columns; mapHeight = rows;
        map.resize(size_t(rows * columns) * 4);
        for (size_t place = 0; place < 4; place++) {
            const size_t gain = pattern[place] == 0 ? 0 : pattern[place] == 2 ? 3 : 1 + place / 2;
            for (size_t i = 0; i < size_t(rows * columns); i++) {
                const int bits = whole(start(place) + 76 + i * 4);
                memcpy(&map[i * 4 + gain], &bits, 4);
            }
        }
        sensorRows = int(std::lround(real(start(0) + 40) * (rows - 1) * height));
        top = int(std::lround(-real(start(0) + 56) * height));
    }
};

/** Colour temperature of a white point, after McCamy. */
inline double temperature(const Three &xyz) {
    const double sum = xyz[0] + xyz[1] + xyz[2], n = (xyz[0] / sum - 0.3320) / (0.1858 - xyz[1] / sum);
    return ((449 * n + 3525) * n + 6823.3) * n + 5520.33;
}

/** From XYZ to sensor colours in light of [kelvin], between the maker's measurements. */
inline Matrix sensorAt(const std::vector<Light> &lights, double kelvin) {
    const auto [warm, cool] = std::minmax_element(lights.begin(), lights.end(), [](const Light &a, const Light &b) { return a.kelvin < b.kelvin; });
    const double t = std::clamp(kelvin, warm->kelvin, cool->kelvin), share = cool->kelvin > warm->kelvin ? (1 / t - 1 / warm->kelvin) / (1 / cool->kelvin - 1 / warm->kelvin) : 1;
    Matrix m;
    for (size_t i = 0; i < 9; i++) m.m[i] = share * cool->fromXyz.m[i] + (1 - share) * warm->fromXyz.m[i];
    return m;
}

/** What a grey surface looks like to the sensor, and the matrix from balanced sensor colours to BT.2020. */
struct Colours { Three grey; Matrix toBt2020; };

inline Colours coloursOf(const Facts &f) {
    // Without what the camera said it is daylight of 5500 K.
    Three grey = f.neutral.value_or(Three{1, 1, 1});
    if (!f.neutral && !f.lights.empty()) {
        constexpr double x = 0.33239, y = 0.34076;
        grey = sensorAt(f.lights, 5500) * Three{x / y, 1, (1 - x - y) / y};
        grey = {grey[0] / grey[1], 1, grey[2] / grey[1]};
    }
    if (f.forward) return {grey, (SRGB_TO_BT2020 * SRGB_TO_XYZ_D50.inverse() * *f.forward).balanced()};
    if (f.lights.empty()) return {grey, Matrix::diagonal({1, 1, 1})};
    // The matrix depends on the light's temperature, which follows from the matrix; this settles within a few rounds.
    Matrix sensor;
    Three white = D65;
    for (int i = 0; i < 20; i++) {
        sensor = sensorAt(f.lights, temperature(white));
        white = sensor.inverse() * grey;
    }
    const Three seen = BRADFORD * Three{white[0] / white[1], 1, white[2] / white[1]}, wanted = BRADFORD * D65;
    const Matrix adapted = BRADFORD.inverse() * Matrix::diagonal({wanted[0] / seen[0], wanted[1] / seen[1], wanted[2] / seen[2]}) * BRADFORD;
    return {grey, (BT2020.inverse() * adapted * sensor.inverse() * Matrix::diagonal(grey)).balanced()};
}

// region Logs. All count light the same way: 1 is a perfectly white surface, 0.18 is middle grey.

/** From light to a code value, 0..1, as the curve's maker defines it. */
inline double logC3(double x) { return x > 0.010591 ? 0.247190 * std::log10(5.555556 * x + 0.052272) + 0.385537 : 5.367655 * x + 0.092809; }
inline double lightOfLogC3(double c) { return c > 5.367655 * 0.010591 + 0.092809 ? (std::pow(10, (c - 0.385537) / 0.247190) - 0.052272) / 5.555556 : (c - 0.092809) / 5.367655; }
inline double sLog3(double x) { return (x >= 0.01125 ? 420 + std::log10((x + 0.01) / 0.19) * 261.5 : x * (171.2102946929 - 95) / 0.01125 + 95) / 1023; }
inline double vLog(double x) { return x >= 0.01 ? 0.241514 * std::log10(x + 0.00873) + 0.598206 : 5.6 * x + 0.125; }
inline double intermediate(double x) { return x > 0.00262409 ? (std::log2(x + 0.0075) + 7) * 0.07329248 : x * 10.44426855; }

struct Log {
    const char *name, *suffix;
    int curve;                // as in Shape of developer.h
    Matrix toXyz;             // from its colours
    double (*code)(double);   // null for a curve that our processing has itself
};

inline const Log LOGS[] = {
    {"O-Log2", "_OLog2", 0, BT2020, nullptr},
    {"LogC3 / Wide Gamut 3", "_LogC3", 1, {{0.638008, 0.214704, 0.097744, 0.291954, 0.823841, -0.115795, 0.002798, -0.067034, 1.153294}}, nullptr},
    {"S-Log3 / S-Gamut3.Cine", "_SLog3", 1, Matrix::primaries(0.766, 0.275, 0.225, 0.800, 0.089, -0.087), sLog3},
    {"V-Log / V-Gamut", "_VLog", 1, Matrix::primaries(0.730, 0.280, 0.165, 0.840, 0.100, -0.030), vLog},
    {"DaVinci Intermediate / Wide Gamut", "_DI", 1, Matrix::primaries(0.8000, 0.3130, 0.1682, 0.9877, 0.0790, -0.1155), intermediate},
};

/** How a clip looks on an ordinary screen, as in Rec709.kt: middle grey at 42 %, white at 79 %, and everything brighter rolls off. */
inline double rec709(double x) {
    const auto roll = [](double light) { const double v = std::pow(light, 1.3); return v / (v + 0.8); };
    return std::pow(roll(std::clamp(x, 0.0, 12.0)) / roll(12), 1 / 2.4);
}
inline const Log SCREEN{"Rec.709", "", 1, Matrix::primaries(0.64, 0.33, 0.30, 0.60, 0.15, 0.06), rec709};

constexpr int TABLE_POINTS = 65; // at most 0.8 of 1023 codes wrong

/** For Shape::table: the other makers' codes for those of LogC3, which reaches further up than any clip. The colours are theirs already, so each channel goes by itself. */
inline std::vector<float> tableOf(const Log &log) {
    std::vector<float> table;
    if (!log.code) return table;
    std::array<float, TABLE_POINTS> codes;
    for (int i = 0; i < TABLE_POINTS; i++) codes[size_t(i)] = float(std::clamp(log.code(lightOfLogC3(i / (TABLE_POINTS - 1.0))), 0.0, 1.0));
    for (const float blue : codes) for (const float green : codes) for (const float red : codes) table.insert(table.end(), {red, green, blue, 1.0f});
    return table;
}

// endregion
