// How the phone app looks, for a window on a PC: its glass, corners, springs, letters and icons. The numbers and shaders are those of Glass.kt, Drop.kt, Squircle.kt,
// Motion.kt and Theme.kt, and the letters and icons are the app's own files, built into the program by window.rc. Places are in the app's dp, which are 1/96 inch here.
#pragma once

#include <algorithm>
#include <cmath>
#include <map>
#include <numbers>
#include <optional>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

#include <windows.h>
#include <d2d1_1.h>
#include <d2d1effects.h>
#include <d3d11.h>
#include <d3dcompiler.h>
#include <dwrite_3.h>
#include <dxgi1_3.h>
#include <wrl/client.h>

using Microsoft::WRL::ComPtr;

struct Box {
    float x = 0, y = 0, w = 0, h = 0;
    float right() const { return x + w; }
    float bottom() const { return y + h; }
    float middleX() const { return x + w / 2; }
    float middleY() const { return y + h / 2; }
    float least() const { return std::min(w, h); }
    Box inset(float by) const { return {x + by, y + by, w - 2 * by, h - 2 * by}; }
    Box moved(float dx, float dy) const { return {x + dx, y + dy, w, h}; }
    /** A box of this size in the middle of it. */
    Box middle(float width, float height) const { return {middleX() - width / 2, middleY() - height / 2, width, height}; }
    bool has(float px, float py) const { return px >= x && px < right() && py >= y && py < bottom(); }
};

struct Colour { float r, g, b, a = 1; };
constexpr Colour hex(unsigned rgb, float a = 1) { return {float(rgb >> 16 & 255) / 255, float(rgb >> 8 & 255) / 255, float(rgb & 255) / 255, a}; }
constexpr Colour BODY = hex(0x000000), BAND = hex(0x000000, 0xB8 / 255.0f), ENGRAVED = hex(0xFFFFFF), SLAB = hex(0x1C1C1E), FAINT = hex(0xC6CAD2), HAND = hex(0xFFD60A);
constexpr Colour faded(Colour c, float a) { return {c.r, c.g, c.b, c.a * a}; }
constexpr Colour mixed(Colour a, Colour b, float t) { return {a.r + (b.r - a.r) * t, a.g + (b.g - a.g) * t, a.b + (b.b - a.b) * t, a.a + (b.a - a.a) * t}; }

// region Motion

/** A spring the way Apple describes them: one swing takes [seconds], and it goes past its goal by more the larger [bounce] is. */
struct Swing { float seconds, bounce = 0; };
constexpr Swing TOUCH{0.15f, 0.14f}, SNAPPY{0.35f, 0.15f}, SMOOTH{0.38f}, BOUNCY{0.5f, 0.3f}, AWAY{0.26f};

/** Something that moves. It goes on from where it is and as fast as it is, so it can turn around halfway. */
struct Spring {
    float value = 0, speed = 0, goal = 0;
    Swing swing = SMOOTH;
    /** So close to its goal it is there; 0.02 is enough for places. */
    float close = 0.002f;
    int stepped = -1; // the last picture it was asked for

    void go(float to, Swing how) { goal = to; swing = how; }
    void jump(float to) { value = goal = to; speed = 0; }
    /** Whether it still moves after [dt] seconds more. */
    bool step(float dt) {
        const float w = 2 * std::numbers::pi_v<float> / swing.seconds, z = 1 - swing.bounce, x = value - goal;
        if (std::abs(x) < close && std::abs(speed) < close * w) return jump(goal), false;
        const float e = std::exp(-z * w * dt);
        if (z >= 1) {
            const float c = speed + w * x;
            value = goal + (x + c * dt) * e;
            speed = (speed - c * w * dt) * e;
        } else {
            const float turns = w * std::sqrt(1 - z * z), b = (speed + z * w * x) / turns, c = std::cos(turns * dt), s = std::sin(turns * dt);
            value = goal + e * (x * c + b * s);
            speed = e * ((b * turns - z * w * x) * c - (x * turns + z * w * b) * s);
        }
        return true;
    }
};

/** What is on glass comes a little after it and goes a little before it. */
inline float seen(float there) {
    const float t = std::clamp((there - 0.15f) / 0.85f, 0.0f, 1.0f);
    return t * t * (3 - 2 * t);
}

// endregion

// region Corners

/** (x / wide)^power + (y / high)^power = 1, see Squircle.kt. */
struct Bend { float wide, high, power; };

inline Bend bend(float corner, float width, float height) {
    constexpr float MOST = 1.53f;
    const float half = std::min(width, height) / 2, round = std::max(std::min(corner, half), 0.01f), tight = std::max(std::min(round * MOST, half), round);
    const float along = std::max(std::min(tight * (1 + 0.12f * (MOST - tight / round) / (MOST - 1)), std::max(width, height) / 2), tight), middle = 1 - std::sqrt(0.5f);
    const float power = -2 * std::log(2.0f) / (std::log(1 - middle * round / tight) + std::log(1 - middle * round / along));
    return width > height ? Bend{along, tight, power} : Bend{tight, along, power};
}

constexpr float PILL = 100;

// endregion

enum class Style { TITLE, VALUE, FORMAT, CHOICE, BODY, LABEL, NARROW };
/** As in Theme.kt: size, height of a line, weight, space between letters. */
struct Letters { float size, line; int weight; float spacing; };
constexpr Letters LETTERS[] = {{32, 38, 700, 0.38f}, {17, 21, 600, 0.37f}, {14, 18, 600, 0.48f}, {14, 18, 500, 0.48f}, {14, 19, 400, 0.48f}, {12, 16, 400, 0.54f}, {12, 16, 500, 0.54f}};

/** The same numbers as in window.rc. */
enum Resource { ICON = 1, FONTS = 10, CLOSE = 20, CHECK, EXPORT, INFO, ADD, REPEAT, WARNING, CLOSE_SMALL, EDITOR };

inline void sure(HRESULT done, const char *what) {
    if (FAILED(done)) throw std::runtime_error(std::string(what) + " failed");
}

/** A file that window.rc built in. */
inline std::pair<const char *, DWORD> resource(int id) {
    const HRSRC place = FindResourceW(nullptr, MAKEINTRESOURCEW(id), MAKEINTRESOURCEW(10)); // RT_RCDATA
    return {static_cast<const char *>(LockResource(LoadResource(nullptr, place))), SizeofResource(nullptr, place)};
}

/** Draws into a window. Everything between begin() and end() is one picture. */
class Canvas {
    struct Picture {
        ComPtr<ID3D11Texture2D> texture;
        ComPtr<ID3D11RenderTargetView> target;
        ComPtr<ID3D11ShaderResourceView> source;
        ComPtr<ID2D1Bitmap1> bitmap;
    };
    struct Stroke { ComPtr<ID2D1PathGeometry> shape; float width; };
    /** For the shaders, in pixels. */
    struct Values {
        float middle[2], extent[2], corner[3], bezel, lifted, touched, there, dp, finger[2], size[2];
    };

    HWND window = nullptr;
    ComPtr<ID3D11Device> device;
    ComPtr<ID3D11DeviceContext> chip;
    ComPtr<IDXGISwapChain1> chain;
    ComPtr<ID2D1Factory1> factory;
    ComPtr<ID2D1DeviceContext> draw;
    ComPtr<ID2D1SolidColorBrush> brush;
    ComPtr<ID2D1StrokeStyle> round;
    ComPtr<ID2D1Effect> blur;
    ComPtr<IDWriteFactory5> letters;
    ComPtr<IDWriteInMemoryFontFileLoader> loader;
    ComPtr<IDWriteTextFormat> formats[std::size(LETTERS)];
    ComPtr<IDWriteTypography> numbers;
    ComPtr<ID3D11VertexShader> everywhere;
    ComPtr<ID3D11PixelShader> lens, drop, shrink;
    ComPtr<ID3D11Buffer> values;
    ComPtr<ID3D11SamplerState> smooth;
    ComPtr<ID3D11BlendState> over;
    ComPtr<ID3D11RasterizerState> cut;
    Picture screen, behind, written, small;
    std::map<int, std::vector<Stroke>> icons;
    int width = 0, height = 0;
    bool shrunk = false;

    static const char *shaders();

    void makeDevice() {
        const D3D_FEATURE_LEVEL level = D3D_FEATURE_LEVEL_10_0;
        for (const D3D_DRIVER_TYPE kind : {D3D_DRIVER_TYPE_HARDWARE, D3D_DRIVER_TYPE_WARP}) {
            if (SUCCEEDED(D3D11CreateDevice(nullptr, kind, nullptr, D3D11_CREATE_DEVICE_BGRA_SUPPORT, &level, 1, D3D11_SDK_VERSION, &device, nullptr, &chip))) break;
        }
        if (!device) throw std::runtime_error("This PC has no graphics that this window could be drawn with.");
        ComPtr<IDXGIDevice> dxgi;
        ComPtr<IDXGIAdapter> adapter;
        ComPtr<IDXGIFactory2> chains;
        ComPtr<ID2D1Device> flat;
        sure(device.As(&dxgi), "the graphics");
        sure(dxgi->GetAdapter(&adapter), "the graphics");
        sure(adapter->GetParent(IID_PPV_ARGS(&chains)), "the graphics");
        DXGI_SWAP_CHAIN_DESC1 about{};
        about.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        about.SampleDesc.Count = 1;
        about.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
        about.BufferCount = 2;
        about.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
        sure(chains->CreateSwapChainForHwnd(device.Get(), window, &about, nullptr, nullptr, &chain), "the window's pictures");
        chains->MakeWindowAssociation(window, DXGI_MWA_NO_ALT_ENTER);
        sure(factory->CreateDevice(dxgi.Get(), &flat), "Direct2D");
        sure(flat->CreateDeviceContext(D2D1_DEVICE_CONTEXT_OPTIONS_NONE, &draw), "Direct2D");
        sure(draw->CreateSolidColorBrush(D2D1::ColorF(0, 0, 0), &brush), "Direct2D");
        sure(draw->CreateEffect(CLSID_D2D1GaussianBlur, &blur), "Direct2D");
        draw->SetTextAntialiasMode(D2D1_TEXT_ANTIALIAS_MODE_GRAYSCALE);
        // Their true shapes, as on the phone: fitted to the pixels they are a fifth bolder.
        ComPtr<IDWriteRenderingParams> even;
        if (SUCCEEDED(static_cast<IDWriteFactory *>(letters.Get())->CreateCustomRenderingParams(1, 0, 0, DWRITE_PIXEL_GEOMETRY_FLAT, DWRITE_RENDERING_MODE_OUTLINE, &even))) draw->SetTextRenderingParams(even.Get());

        const auto compiled = [](const char *name, const char *model) {
            ComPtr<ID3DBlob> code, said;
            if (FAILED(D3DCompile(shaders(), strlen(shaders()), nullptr, nullptr, nullptr, name, model, D3DCOMPILE_OPTIMIZATION_LEVEL3, 0, &code, &said))) throw std::runtime_error(said ? static_cast<const char *>(said->GetBufferPointer()) : name);
            return code;
        };
        const auto pixels = [&](const char *name, ComPtr<ID3D11PixelShader> &into) {
            const auto code = compiled(name, "ps_4_0");
            sure(device->CreatePixelShader(code->GetBufferPointer(), code->GetBufferSize(), nullptr, &into), name);
        };
        const auto code = compiled("everywhere", "vs_4_0");
        sure(device->CreateVertexShader(code->GetBufferPointer(), code->GetBufferSize(), nullptr, &everywhere), "everywhere");
        pixels("lens", lens);
        pixels("drop", drop);
        pixels("shrink", shrink);

        D3D11_BUFFER_DESC room{};
        room.ByteWidth = sizeof(Values);
        room.BindFlags = D3D11_BIND_CONSTANT_BUFFER;
        sure(device->CreateBuffer(&room, nullptr, &values), "the graphics");
        D3D11_SAMPLER_DESC reads{};
        reads.Filter = D3D11_FILTER_MIN_MAG_MIP_LINEAR;
        reads.AddressU = reads.AddressV = reads.AddressW = D3D11_TEXTURE_ADDRESS_CLAMP;
        sure(device->CreateSamplerState(&reads, &smooth), "the graphics");
        D3D11_BLEND_DESC lies{};
        lies.RenderTarget[0] = {TRUE, D3D11_BLEND_ONE, D3D11_BLEND_INV_SRC_ALPHA, D3D11_BLEND_OP_ADD, D3D11_BLEND_ONE, D3D11_BLEND_INV_SRC_ALPHA, D3D11_BLEND_OP_ADD, D3D11_COLOR_WRITE_ENABLE_ALL};
        sure(device->CreateBlendState(&lies, &over), "the graphics");
        D3D11_RASTERIZER_DESC fills{};
        fills.FillMode = D3D11_FILL_SOLID;
        fills.CullMode = D3D11_CULL_NONE;
        fills.ScissorEnable = TRUE;
        fills.DepthClipEnable = TRUE;
        sure(device->CreateRasterizerState(&fills, &cut), "the graphics");
    }

    void makeLetters() {
        sure(DWriteCreateFactory(DWRITE_FACTORY_TYPE_ISOLATED, __uuidof(IDWriteFactory5), &letters), "DirectWrite");
        ComPtr<IDWriteFontSetBuilder1> set;
        ComPtr<IDWriteFontSet> fonts;
        ComPtr<IDWriteFontCollection1> all;
        sure(letters->CreateInMemoryFontFileLoader(&loader), "DirectWrite");
        sure(letters->RegisterFontFileLoader(loader.Get()), "DirectWrite");
        sure(letters->CreateFontSetBuilder(&set), "DirectWrite");
        for (int i = 0; i < 4; i++) {
            ComPtr<IDWriteFontFile> file;
            const auto [data, bytes] = resource(FONTS + i);
            sure(loader->CreateInMemoryFontFileReference(letters.Get(), data, bytes, nullptr, &file), "a font");
            sure(set->AddFontFile(file.Get()), "a font");
        }
        sure(set->CreateFontSet(&fonts), "the fonts");
        sure(letters->CreateFontCollectionFromFontSet(fonts.Get(), &all), "the fonts");
        // Each weight may call itself a family of its own.
        std::map<int, std::wstring> families;
        for (UINT32 i = 0; i < all->GetFontFamilyCount(); i++) {
            ComPtr<IDWriteFontFamily1> family;
            ComPtr<IDWriteLocalizedStrings> names;
            wchar_t name[100];
            sure(all->GetFontFamily(i, &family), "the fonts");
            sure(family->GetFamilyNames(&names), "the fonts");
            sure(names->GetString(0, name, 100), "the fonts");
            for (UINT32 k = 0; k < family->GetFontCount(); k++) {
                ComPtr<IDWriteFont3> font;
                sure(family->GetFont(k, &font), "the fonts");
                if (font->GetSimulations() == DWRITE_FONT_SIMULATIONS_NONE) families[font->GetWeight()] = name;
            }
        }
        for (size_t i = 0; i < std::size(LETTERS); i++) {
            const Letters &l = LETTERS[i];
            sure(letters->CreateTextFormat(families[l.weight].c_str(), all.Get(), DWRITE_FONT_WEIGHT(l.weight), DWRITE_FONT_STYLE_NORMAL, DWRITE_FONT_STRETCH_NORMAL, l.size, L"en-us", &formats[i]), "the fonts");
        }
        sure(letters->CreateTypography(&numbers), "the fonts");
        numbers->AddFontFeature({DWRITE_FONT_FEATURE_TAG_TABULAR_FIGURES, 1});
    }

    /** The lines of one of the app's icons. They only use M, L, H, V, A, Q and Z. */
    void makeIcon(int id) {
        const auto [data, bytes] = resource(id);
        const std::string xml(data, bytes);
        const auto value = [&](const char *name, size_t from, size_t to) {
            const size_t at = xml.find(std::string(name) + "=\"", from);
            if (at >= to) return std::string();
            const size_t start = at + strlen(name) + 2;
            return xml.substr(start, xml.find('"', start) - start);
        };
        for (size_t at = xml.find("<path"); at != std::string::npos;) {
            const size_t next = xml.find("<path", at + 1);
            Stroke stroke{nullptr, std::stof(value("android:strokeWidth", at, next))};
            ComPtr<ID2D1GeometrySink> sink;
            sure(factory->CreatePathGeometry(&stroke.shape), "an icon");
            sure(stroke.shape->Open(&sink), "an icon");
            const std::string path = value("android:pathData", at, next);
            const char *p = path.c_str();
            const auto number = [&] {
                while (*p == ',' || *p == ' ') p++;
                char *end;
                const float n = strtof(p, &end);
                p = end;
                return n;
            };
            D2D1_POINT_2F here{}, start{};
            const auto point = [&] { const float x = number(); return here = {x, number()}; };
            bool open = false;
            for (char command = 0; *p;) {
                if (isalpha(*p)) command = *p++;
                switch (command) {
                    case 'M':
                        if (open) sink->EndFigure(D2D1_FIGURE_END_OPEN);
                        start = point();
                        sink->BeginFigure(start, D2D1_FIGURE_BEGIN_HOLLOW);
                        open = true;
                        command = 'L';
                        break;
                    case 'L': sink->AddLine(point()); break;
                    case 'H': here.x = number(); sink->AddLine(here); break;
                    case 'V': here.y = number(); sink->AddLine(here); break;
                    case 'Q': { const auto by = point(); sink->AddQuadraticBezier({by, point()}); break; }
                    case 'A': {
                        const float rx = number(), ry = number(), turned = number();
                        // The two flags may have no space after them.
                        const auto flag = [&] { while (*p == ',' || *p == ' ') p++; return *p++ == '1'; };
                        const bool large = flag(), clockwise = flag();
                        sink->AddArc({point(), {rx, ry}, turned, clockwise ? D2D1_SWEEP_DIRECTION_CLOCKWISE : D2D1_SWEEP_DIRECTION_COUNTER_CLOCKWISE, large ? D2D1_ARC_SIZE_LARGE : D2D1_ARC_SIZE_SMALL});
                        break;
                    }
                    case 'Z': sink->EndFigure(D2D1_FIGURE_END_CLOSED); open = false; here = start; break;
                    default: throw std::runtime_error("an icon has something unknown");
                }
                while (*p == ' ' || *p == '\n') p++;
            }
            if (open) sink->EndFigure(D2D1_FIGURE_END_OPEN);
            sure(sink->Close(), "an icon");
            icons[id].push_back(stroke);
            at = next;
        }
    }

    Picture picture(UINT w, UINT h, bool drawn) {
        Picture made;
        D3D11_TEXTURE2D_DESC about{};
        about.Width = w;
        about.Height = h;
        about.MipLevels = about.ArraySize = about.SampleDesc.Count = 1;
        about.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        about.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
        sure(device->CreateTexture2D(&about, nullptr, &made.texture), "a picture");
        sure(device->CreateShaderResourceView(made.texture.Get(), nullptr, &made.source), "a picture");
        finish(made, drawn, D2D1_BITMAP_OPTIONS_TARGET);
        return made;
    }

    void finish(Picture &made, bool drawn, D2D1_BITMAP_OPTIONS use) {
        sure(device->CreateRenderTargetView(made.texture.Get(), nullptr, &made.target), "a picture");
        if (!drawn) return;
        ComPtr<IDXGISurface> surface;
        sure(made.texture.As(&surface), "a picture");
        sure(draw->CreateBitmapFromDxgiSurface(surface.Get(), D2D1::BitmapProperties1(use, D2D1::PixelFormat(DXGI_FORMAT_B8G8R8A8_UNORM, D2D1_ALPHA_MODE_PREMULTIPLIED), 96 * dp, 96 * dp), &made.bitmap), "a picture");
    }

    /** Lets a shader draw on [onto], only in [where]. */
    void run(ID3D11PixelShader *shader, const Picture &from, const Picture &onto, UINT w, UINT h, D3D11_RECT where, const Values &with, bool blends) {
        chip->UpdateSubresource(values.Get(), 0, nullptr, &with, 0, 0);
        const D3D11_VIEWPORT all{0, 0, float(w), float(h), 0, 1};
        ID3D11ShaderResourceView *const none = nullptr;
        chip->PSSetShaderResources(0, 1, &none);
        chip->OMSetRenderTargets(1, onto.target.GetAddressOf(), nullptr);
        chip->OMSetBlendState(blends ? over.Get() : nullptr, nullptr, 0xFFFFFFFF);
        chip->OMSetDepthStencilState(nullptr, 0);
        chip->RSSetState(cut.Get());
        chip->RSSetViewports(1, &all);
        chip->RSSetScissorRects(1, &where);
        chip->IASetInputLayout(nullptr);
        chip->IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
        chip->VSSetShader(everywhere.Get(), nullptr, 0);
        chip->GSSetShader(nullptr, nullptr, 0);
        chip->PSSetShader(shader, nullptr, 0);
        chip->PSSetConstantBuffers(0, 1, values.GetAddressOf());
        chip->PSSetSamplers(0, 1, smooth.GetAddressOf());
        chip->PSSetShaderResources(0, 1, from.source.GetAddressOf());
        chip->Draw(3, 0);
        chip->PSSetShaderResources(0, 1, &none);
        ID3D11RenderTargetView *const nowhere = nullptr;
        chip->OMSetRenderTargets(1, &nowhere, nullptr);
    }

    Values about(Box place, float corner) const {
        const Bend b = bend(corner, place.w, place.h);
        return {{place.middleX() * dp, place.middleY() * dp}, {place.w / 2 * dp, place.h / 2 * dp}, {b.wide * dp, b.high * dp, b.power}, 0, 0, 0, 1, dp, {0, 0}, {float(width), float(height)}};
    }

    D3D11_RECT pixels(Box place) const {
        return {std::max(LONG(std::floor(place.x * dp)), 0L), std::max(LONG(std::floor(place.y * dp)), 0L), std::min(LONG(std::ceil(place.right() * dp)), LONG(width)), std::min(LONG(std::ceil(place.bottom() * dp)), LONG(height))};
    }

    void use(const Picture &picture) { draw->SetTarget(picture.bitmap.Get()); }

    ComPtr<ID2D1PathGeometry> squircle(Box b, float corner) {
        ComPtr<ID2D1PathGeometry> shape;
        ComPtr<ID2D1GeometrySink> sink;
        factory->CreatePathGeometry(&shape);
        shape->Open(&sink);
        constexpr int STEPS = 32;
        const Bend c = bend(corner, b.w, b.h);
        const auto cut = [&](int step) { return 1 - std::pow(std::max(std::cos(float(step) * std::numbers::pi_v<float> / 2 / STEPS), 0.0f), 2 / c.power); };
        sink->BeginFigure({b.x + c.wide, b.y}, D2D1_FIGURE_BEGIN_FILLED);
        for (int quarter = 0; quarter < 4; quarter++) for (int i = 0; i <= STEPS; i++) {
            const float m = cut(i), n = cut(STEPS - i);
            sink->AddLine(quarter == 0 ? D2D1_POINT_2F{b.right() - c.wide * n, b.y + c.high * m} : quarter == 1 ? D2D1_POINT_2F{b.right() - c.wide * m, b.bottom() - c.high * n} :
                quarter == 2 ? D2D1_POINT_2F{b.x + c.wide * n, b.bottom() - c.high * m} : D2D1_POINT_2F{b.x + c.wide * m, b.y + c.high * n});
        }
        sink->EndFigure(D2D1_FIGURE_END_CLOSED);
        sink->Close();
        return shape;
    }

    ID2D1SolidColorBrush *paint(Colour c) {
        brush->SetColor({c.r, c.g, c.b, c.a * alpha});
        return brush.Get();
    }

    ComPtr<IDWriteTextLayout> laid(const std::wstring &words, Style style, float room) {
        ComPtr<IDWriteTextLayout> layout;
        ComPtr<IDWriteTextLayout1> spaced;
        const Letters &l = LETTERS[int(style)];
        const DWRITE_TEXT_RANGE all{0, UINT32(words.size())};
        sure(letters->CreateTextLayout(words.data(), UINT32(words.size()), formats[int(style)].Get(), room, 10000, &layout), "the letters");
        layout->SetWordWrapping(room < 10000 ? DWRITE_WORD_WRAPPING_WRAP : DWRITE_WORD_WRAPPING_NO_WRAP);
        layout->SetLineSpacing(DWRITE_LINE_SPACING_METHOD_UNIFORM, l.line, (l.line - NATURAL * l.size) / 2 + ASCENT * l.size);
        layout->SetTypography(numbers.Get(), all);
        if (SUCCEEDED(layout.As(&spaced))) spaced->SetCharacterSpacing(l.spacing / 2, l.spacing / 2, 0, all);
        return layout;
    }

    /** Of the font, for each of its size. */
    static constexpr float ASCENT = 0.952f, NATURAL = 1.193f;

public:
    float dp = 1;
    /** For everything that is drawn. */
    float alpha = 1;
    /** Where glass that is touched lights up. */
    float fingerX = 0, fingerY = 0;
    /** Changes when the graphics card was lost and with it all pictures. */
    int life = 0;

    void start(HWND on) {
        window = on;
        const D2D1_FACTORY_OPTIONS plain{};
        sure(D2D1CreateFactory(D2D1_FACTORY_TYPE_SINGLE_THREADED, __uuidof(ID2D1Factory1), &plain, &factory), "Direct2D");
        sure(factory->CreateStrokeStyle(D2D1::StrokeStyleProperties(D2D1_CAP_STYLE_ROUND, D2D1_CAP_STYLE_ROUND, D2D1_CAP_STYLE_ROUND, D2D1_LINE_JOIN_ROUND), nullptr, 0, &round), "Direct2D");
        makeLetters();
        for (int id = CLOSE; id <= EDITOR; id++) makeIcon(id);
        makeDevice();
    }

    Box room() const { return {0, 0, float(width) / dp, float(height) / dp}; }

    /** False when there is nothing to draw on. */
    bool begin() {
        RECT all;
        GetClientRect(window, &all);
        const float scale = float(GetDpiForWindow(window)) / 96;
        if (all.right < 1 || all.bottom < 1) return false;
        if (all.right != width || all.bottom != height || scale != dp || !screen.target) {
            draw->SetTarget(nullptr);
            screen = behind = written = small = {};
            chip->ClearState();
            chip->Flush();
            dp = scale;
            width = all.right;
            height = all.bottom;
            sure(chain->ResizeBuffers(0, UINT(width), UINT(height), DXGI_FORMAT_UNKNOWN, 0), "the window's pictures");
            sure(chain->GetBuffer(0, IID_PPV_ARGS(&screen.texture)), "the window's pictures");
            finish(screen, true, D2D1_BITMAP_OPTIONS_TARGET | D2D1_BITMAP_OPTIONS_CANNOT_DRAW);
            behind = picture(UINT(width), UINT(height), true);
            written = picture(UINT(width), UINT(height), true);
            small = picture(UINT(width + 3) / 4, UINT(height + 3) / 4, false);
            draw->SetDpi(96 * dp, 96 * dp);
        }
        use(screen);
        draw->BeginDraw();
        draw->Clear(D2D1::ColorF(0, 0, 0));
        return true;
    }

    /** Waits for the screen. False when the picture was lost and has to be drawn again. */
    bool end() {
        const HRESULT drawn = draw->EndDraw(), shown = SUCCEEDED(drawn) ? chain->Present(1, 0) : drawn;
        if (shown == DXGI_STATUS_OCCLUDED) Sleep(30);
        if (SUCCEEDED(shown)) return true;
        screen = behind = written = small = {};
        draw.Reset(); brush.Reset(); blur.Reset(); chain.Reset(); chip.Reset(); device.Reset();
        width = height = 0;
        life++;
        makeDevice();
        return false;
    }

    /** [paints] what glass lies on, and shows so much of it. */
    template <class F> void onGlass(float there, F &&paints) {
        const float before = std::exchange(alpha, 1.0f);
        use(behind);
        draw->Clear(D2D1::ColorF(0, 0, 0));
        paints();
        use(screen);
        draw->DrawBitmap(behind.bitmap.Get(), nullptr, there, D2D1_INTERPOLATION_MODE_NEAREST_NEIGHBOR);
        alpha = before;
        shrunk = false;
    }

    /** A piece of glass on what onGlass() painted. At [lifted] 0 it is flat, and between that and 1 all that makes it glass grows. */
    void glass(Box rests, float corner, float touched, float lifted, float there) {
        if (there <= 0) return;
        const float grows = std::min(rests.least() * 0.08f, 5.0f) * touched;
        const Box place = rests.inset(-grows);
        Values with = about(place, corner);
        lifted = std::clamp(lifted, 0.0f, 1.0f);
        with.bezel = std::min(18.0f, 0.95f * place.least() / 2) * dp;
        with.lifted = lifted;
        with.touched = std::max(touched, 0.0f);
        with.there = there;
        with.finger[0] = fingerX * dp;
        with.finger[1] = fingerY * dp;
        draw->EndDraw(); // what goes wrong is seen in end()
        if (lifted > 0 && !shrunk) {
            const UINT w = UINT(width + 3) / 4, h = UINT(height + 3) / 4;
            run(shrink.Get(), behind, small, w, h, {0, 0, LONG(w), LONG(h)}, with, false);
            shrunk = true;
        }
        // Of whole blocks of four, as that one is.
        with.size[0] = float((width + 3) / 4 * 4);
        with.size[1] = float((height + 3) / 4 * 4);
        run(lens.Get(), small, screen, UINT(width), UINT(height), pixels(place.inset(-13)), with, true);
        draw->BeginDraw();
    }

    /** What [writes] draws in [row], and over it a drop of clear glass at [place] that makes it larger and gives it the colour of what is chosen. */
    template <class F> void liquid(Box row, Box place, float lifted, F &&writes) {
        if (lifted <= 0) return writes();
        const float before = std::exchange(alpha, 1.0f);
        use(written);
        draw->Clear(D2D1::ColorF(0, 0, 0, 0));
        writes();
        use(screen);
        alpha = before;
        Values with = about(place, PILL);
        with.lifted = std::min(lifted, 1.0f);
        with.there = alpha;
        draw->EndDraw(); // what goes wrong is seen in end()
        run(drop.Get(), written, screen, UINT(width), UINT(height), pixels(row.inset(-28)), with, true);
        draw->BeginDraw();
    }

    /** What [draws] does, coming into focus as [there] goes from 0 to 1. No glass in it. */
    template <class F> void appearing(float there, F &&draws) {
        const float clear = seen(there), before = alpha;
        if (clear <= 0) return;
        alpha *= clear;
        // The radius that Android takes, as the deviation it makes of it.
        const float soft = 8 * (1 - clear) * 0.577f;
        ComPtr<ID2D1CommandList> list;
        if (soft < 0.3f || FAILED(draw->CreateCommandList(&list))) {
            draws();
            alpha = before;
            return;
        }
        ComPtr<ID2D1Image> onto;
        draw->GetTarget(&onto);
        draw->SetTarget(list.Get());
        draws();
        draw->SetTarget(onto.Get());
        list->Close();
        blur->SetInput(0, list.Get());
        blur->SetValue(D2D1_GAUSSIANBLUR_PROP_STANDARD_DEVIATION, soft);
        draw->DrawImage(blur.Get());
        blur->SetInput(0, nullptr);
        alpha = before;
    }

    void fill(Box b, Colour c) { draw->FillRectangle({b.x, b.y, b.right(), b.bottom()}, paint(c)); }
    void fill(Box b, float corner, Colour c) { if (b.w > 0 && b.h > 0) draw->FillGeometry(squircle(b, corner).Get(), paint(c)); }
    void circle(Box b, Colour c) { draw->FillEllipse({{b.middleX(), b.middleY()}, b.w / 2, b.h / 2}, paint(c)); }

    /** From [above] to [below], in what has the shape [in] with these corners, if that is given. */
    void shade(Box b, Colour above, Colour below, Box in = {}, float corner = 0) {
        const D2D1_GRADIENT_STOP stops[] = {{0, {above.r, above.g, above.b, above.a * alpha}}, {1, {below.r, below.g, below.b, below.a * alpha}}};
        ComPtr<ID2D1GradientStopCollection> colours;
        ComPtr<ID2D1LinearGradientBrush> falls;
        if (FAILED(draw->CreateGradientStopCollection(stops, 2, &colours)) || FAILED(draw->CreateLinearGradientBrush({{b.x, b.y}, {b.x, b.bottom()}}, colours.Get(), &falls))) return;
        if (corner > 0) draw->FillGeometry(squircle(in, corner).Get(), falls.Get());
        else draw->FillRectangle({b.x, b.y, b.right(), b.bottom()}, falls.Get());
    }

    void icon(int id, Box b, Colour c) {
        draw->SetTransform(D2D1::Matrix3x2F::Scale(b.w / 24, b.h / 24) * D2D1::Matrix3x2F::Translation(b.x, b.y));
        for (const auto &stroke : icons[id]) draw->DrawGeometry(stroke.shape.Get(), paint(c), stroke.width, round.Get());
        draw->SetTransform(D2D1::Matrix3x2F::Identity());
    }

    ComPtr<ID2D1Bitmap1> bitmap(const std::vector<uint8_t> &bgrx, UINT w, UINT h) {
        ComPtr<ID2D1Bitmap1> made;
        draw->CreateBitmap({w, h}, bgrx.data(), w * 4, D2D1::BitmapProperties1(D2D1_BITMAP_OPTIONS_NONE, D2D1::PixelFormat(DXGI_FORMAT_B8G8R8A8_UNORM, D2D1_ALPHA_MODE_IGNORE)), &made);
        return made;
    }

    /** As much of [what] as fills [b], with these corners. */
    void image(ID2D1Bitmap1 *what, Box b, float corner, float there) {
        const auto size = what->GetSize();
        const float scale = std::max(b.w / size.width, b.h / size.height), w = b.w / scale, h = b.h / scale;
        const D2D1_RECT_F part{(size.width - w) / 2, (size.height - h) / 2, (size.width + w) / 2, (size.height + h) / 2}, onto{b.x, b.y, b.right(), b.bottom()};
        if (corner <= 0) return draw->DrawBitmap(what, &onto, alpha * there, D2D1_INTERPOLATION_MODE_HIGH_QUALITY_CUBIC, &part);
        ComPtr<ID2D1ImageBrush> filled;
        const auto place = D2D1::Matrix3x2F::Scale(scale, scale) * D2D1::Matrix3x2F::Translation(b.x - part.left * scale, b.y - part.top * scale);
        if (SUCCEEDED(draw->CreateImageBrush(what, D2D1::ImageBrushProperties({0, 0, size.width, size.height}, D2D1_EXTEND_MODE_CLAMP, D2D1_EXTEND_MODE_CLAMP, D2D1_INTERPOLATION_MODE_HIGH_QUALITY_CUBIC), D2D1::BrushProperties(alpha * there, place), &filled)))
            draw->FillGeometry(squircle(b, corner).Get(), filled.Get());
    }

    struct Size { float w, h; };
    /** Lines are broken at [room]. */
    Size measure(const std::wstring &words, Style style, float room = 10000) {
        DWRITE_TEXT_METRICS m;
        laid(words, style, room)->GetMetrics(&m);
        const Letters &l = LETTERS[int(style)];
        return {m.widthIncludingTrailingWhitespace, m.height - l.line + NATURAL * l.size};
    }

    void text(const std::wstring &words, Style style, float x, float y, Colour c, float room = 10000) {
        const Letters &l = LETTERS[int(style)];
        draw->DrawTextLayout({x, y - (l.line - NATURAL * l.size) / 2}, laid(words, style, room).Get(), paint(c), D2D1_DRAW_TEXT_OPTIONS_NO_SNAP);
    }
    /** In the middle of [b]. */
    void textIn(Box b, const std::wstring &words, Style style, Colour c) {
        const Size size = measure(words, style);
        text(words, style, b.middleX() - size.w / 2, b.middleY() - size.h / 2, c);
    }

    /** [words] with so much left out of the middle that they fit in [room]. */
    std::wstring shortened(const std::wstring &words, Style style, float room) {
        if (measure(words, style).w <= room) return words;
        size_t few = 0, many = words.size();
        const auto cut = [&](size_t keeps) { return words.substr(0, (keeps + 1) / 2) + L"\u2026" + words.substr(words.size() - keeps / 2); };
        while (few + 1 < many) {
            const size_t some = (few + many) / 2;
            (measure(cut(some), style).w <= room ? few : many) = some;
        }
        return cut(few);
    }
};

/** LENS of Glass.kt and DROP of Drop.kt, which explain them. */
inline const char *Canvas::shaders() {
    return R"(
cbuffer Values : register(b0) { float2 middle; float2 extent; float3 corner; float bezel; float lifted; float touched; float there; float dp; float2 finger; float2 size; };
Texture2D from : register(t0);
SamplerState smooth : register(s0);

float4 everywhere(uint i : SV_VertexID) : SV_Position { return float4(i == 1 ? 3 : -1, i == 2 ? -3 : 1, 0, 1); }

float4 eval(float2 p) { return from.SampleLevel(smooth, p / size, 0); }

float edge(float2 p, float2 extent, float3 corner) {
    float2 q = abs(p) - extent, w = max(q / corner.xy + 1, 0);
    if (w.x + w.y <= 0) return max(q.x, q.y);
    float2 bulge = pow(abs(w), corner.z);
    float sum = bulge.x + bulge.y, far = pow(abs(sum), 1 / corner.z);
    return (far - 1) * sum / (far * length(bulge / max(w, 0.0001) / corner.xy));
}
float rim(float2 p) { return edge(p - middle, extent, corner); }
float2 outwards(float2 p) { return normalize(float2(rim(p + float2(1, 0)) - rim(p - float2(1, 0)), rim(p + float2(0, 1)) - rim(p - float2(0, 1))) + 1e-5); }
float most(float3 c) { return max(c.r, max(c.g, c.b)); }

// A quarter as large and a little out of focus.
float4 shrink(float4 at : SV_Position) : SV_Target {
    float2 p = at.xy * 4;
    float3 sum = 0;
    float all = 0;
    for (int y = -2; y <= 2; y++) for (int x = -2; x <= 2; x++) {
        float2 off = float2(x, y);
        float much = exp(-dot(off, off) / 2);
        sum += much * eval(p + off * 1.4 * dp).rgb;
        all += much;
    }
    return float4(sum / all, 1);
}

float4 lens(float4 at : SV_Position) : SV_Target {
    float2 p = at.xy;
    float d = rim(p);
    if (d > 12 * dp) return 0;
    float shade = 0.15 * lifted * exp(-max(rim(p - float2(0, 2 * dp)), 0) / (5 * dp)) * smoothstep(12 * dp, 0, d);
    shade = max(shade, 0.5 * lifted * clamp(0.5 * dp + 0.5 - d, 0, 1));
    float cover = clamp(0.5 - d, 0, 1);
    if (cover <= 0) return float4(0, 0, 0, shade) * there;

    float up = clamp(1 + d / bezel, 0, 1);
    float2 away = up > 0 ? outwards(p) : 0;
    float steep = up * up * up;
    float2 bends = away * bezel * 1.7 * lifted * steep / sqrt(1.6 - 0.9 * steep * steep);
    float3 c = eval(p - bends).rgb;
    if (up > 0) c.rb = float2(eval(p - bends * 0.86).r, eval(p - bends * 1.14).b);
    float light = dot(c, float3(0.2126, 0.7152, 0.0722));
    const float tone = 0.13 + 0.93 * light - 0.56 * light * light;
    c = max(tone + (c - light) * min(tone / max(light, 0.1), 1.6), 0);
    float2 far = (p - finger) / ((26 + 44 * touched) * dp);
    c += touched * (0.05 + 0.17 * exp(-dot(far, far)));

    float4 all = float4(lerp(0.1, min(c, 1), lifted), lerp(0.55, 1, lifted));
    if (up > 0) {
        float3 near = 0.45 * eval(p + away * 8 * dp).rgb + 0.33 * eval(p + away * 20 * dp).rgb + 0.22 * eval(p + away * 36 * dp).rgb;
        float bright = dot(near, float3(0.2126, 0.7152, 0.0722));
        float3 colour = lerp(1, near / max(most(near), 0.05), min(3 * bright, 0.7)) * (1 + bright);
        float stripe = (d + 0.4 * dp) / (0.42 * dp);
        float lit = lifted * (0.42 * exp(-stripe * stripe) + 0.12 * exp(d / (2.7 * dp))) * (away.y * away.y + 0.5 * bright * bright);
        float3 shine = min(colour * lit, 1);
        all = all * (1 - most(shine)) + float4(shine, most(shine));
    }
    return (all * cover + float4(0, 0, 0, shade) * (1 - cover)) * there;
}

float4 drop(float4 at : SV_Position) : SV_Target {
    const float3 chosen = float3(1, 0.8392, 0.0392);
    float2 p = at.xy;
    float4 below = eval(p);
    float d = rim(p);
    if (d > 14 * dp) return below * there;
    float shade = 0.28 * lifted * exp(-max(rim(p - float2(0, 2 * dp)), 0) / (4 * dp)) * smoothstep(14 * dp, 0, d);
    below += float4(0, 0, 0, shade) * (1 - below.a);
    float cover = clamp(0.5 - d, 0, 1);
    if (cover <= 0) return below * there;

    float thick = min(14 * dp, 0.95 * min(extent.x, extent.y));
    float up = clamp(1 + d / thick, 0, 1);
    float2 away = up > 0 ? outwards(p) : 0;
    float steep = up * up * up;
    float2 bends = away * thick * lifted * steep / sqrt(1.6 - 0.9 * steep * steep);
    float2 q = middle + (p - middle) / (1 + 0.12 * lifted);
    float4 red = eval(q - bends * 0.86), green = eval(q - bends), blue = eval(q - bends * 1.14);
    float4 c = float4(red.r, green.g, blue.b, green.a);
    float3 ink = min(float3(most(red.rgb), most(green.rgb), most(blue.rgb)) / 0.78, 1);
    c = lerp(c, float4(ink * chosen, ink.g), min(2 * lifted, 1)) * lerp(1, smoothstep(0, -5 * dp, d), lifted);

    float4 all = c + 0.1 * lifted * (1 - c.a);
    float stripe = (d + 0.4 * dp) / (0.42 * dp);
    float light = lifted * (0.5 * exp(-stripe * stripe) + 0.16 * exp(d / (2.7 * dp))) * (0.25 + 0.75 * away.y * away.y);
    all = all * (1 - light) + light;
    return lerp(below, all, cover) * there;
}
)";
}
