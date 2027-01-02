#pragma once
#ifdef __ANDROID__
#include <android/hardware_buffer.h>
#else
struct AHardwareBuffer; // tools/ucraw2mov has none
#endif
#include <memory>
#include <string>
#include <vector>

#include "clip.h"
#include "opencl.h"

/** What turns one RAW picture into colours. */
struct Look {
    int left, top;           // first RAW pixel of the picture; even
    int stride;              // pixels from one RAW row to the next; the buffer's own description gets it wrong for the camera's
    float black, white;      // in RAW units
    float gains[3];          // white balance for red, green, blue; green or the smallest is 1
    float matrix[9];         // white balanced sensor colours to the clip's, row by row
    float peak;              // light of the sensor's brightest value, where 1 is a white surface
    float noise[2];          // variance S * x + O of a RAW value x between 0 and 1, as the camera estimates it
    float uneven;            // so much too high rows 0 and 2 of every eight are, and rows 4 and 6 too low, in RAW units
    float moved[2];          // where the middle was in the picture before, less where it is now, in pixels of the picture; NAN if nobody knows
    float light;             // how bright the picture was made with exposure, ISO and lift, in stops from anywhere
    int mapWidth, mapHeight; // lens shading, 4 gains (red, green, green, blue) per point
    const float *map;
    int rawWidth, rawHeight; // the part of the RAW buffer that is filled
    int mapTop, mapRows;     // the sensor's rows that the map covers, and how many of them are above the RAW buffer's first
};

/** How the picture is stored: 10-bit 4:2:2, 10-bit 4:2:0, 8-bit 4:2:0 or, for the screen, 8-bit RGB; the last two only for [Developer::pack], with half and all of the colours. RawDeveloper.kt has the same order. */
enum class Layout { P210, P010, NV12, RGBA, PRORES, PRORES_FULL };

/** What stays the same from picture to picture. */
struct Shape {
    int width, height;     // of the developed picture
    int outWidth, outHeight; // of the stored one, before it is turned; smaller when it is moved
    int scale;             // RAW pixels that become one picture pixel in each direction: 1 or 2, or 4 for a glance
    bool glance;           // quick and plain, for the viewfinder; needs a scale of 2 or 4
    int redX, redY;        // where red is in the sensor's 2x2 pattern
    int curve;             // as in Curve of Contract.kt: O-Log2, LogC3
    Layout layout;
    int turn;              // quarter turns clockwise, only for RGBA
    bool mirrored;         // after that, left and right swapped, only for RGBA
    int clean;             // how thoroughly noise is taken out with the help of the pictures before: 0 not at all, 1 fast, 2 well
    int strength;          // how strongly then, from 1 to 3
    int ahead;             // how many finished pictures can be stored later
    bool later;            // finished pictures get their memory with the first ones, which is much of it, and not at once
    bool patient;          // lets everyone else use the chip first; without it they get turns in between
    bool follow() const { return clean || ahead; } // the movement from picture to picture; all have to come in turn then
    std::vector<float> table; // what a look makes of the curve's colours, as lookTable() of Table.kt; empty leaves them
    int tablePoints;
};

/** So many matrices can be used for one picture; Steady.kt uses this many or one. */
constexpr int kMostWarps = 9;

/** Develops RAW16 pictures on the graphics chip. */
class Developer {
public:
    /** Null and [problem] when it can't. */
    static std::unique_ptr<Developer> create(Shape shape, std::string &problem);
    virtual ~Developer() = default;
    /**
     * From the camera's own buffer [raw16] without a copy, or else from [bytes] of memory at [pixels]. Null, or what went wrong. Doesn't wait for the chip, so that it
     * has the next picture before it is done with this one: [raw16] is in use until a [mark] made later is reached.
     */
    virtual const char *develop(AHardwareBuffer *raw16, const void *pixels, size_t bytes, const Look &look) = 0;
    /** Another [Shape::table] of the same size from the next picture on. Null, or what went wrong. */
    virtual const char *wear(const std::vector<float> &look) = 0;
    /** Gets the memory for a clip with [Shape::later] ready, on any thread, so that its first pictures don't have to wait for it. */
    virtual void reserve() = 0;
    /**
     * Instead of [develop], a picture of a clip that is in the curve already, as decoders give it: 10 bits at the top of 16, brightness and, from the value [colours] on, blue
     * and red in turn, for every line or, when [halved], for two. [stride] is in values. Not with [Shape::follow]. Waits until it is done with [pixels].
     */
    virtual const char *take(const void *pixels, size_t bytes, int stride, int colours, bool halved) = 0;
    /** What was developed so far has nothing to do with the next picture. */
    virtual void forget() = 0;
    /** For every block of 16 pixels: where it was before, less where it is now (x, y), how much it differs, how much detail it has. Only with [Shape::follow]. */
    virtual const std::vector<cl::Float4> &motion() = 0;
    /** Stores the one [back] before the newest. [picture] is complete when a [mark] made later is reached. Null, or what went wrong. [warps] is null or has [count] matrices, row by row, from the middle of a stored pixel to its place in the developed picture: one, or one for each edge of equally high bands of that picture. With a [share] below 1 it only covers so much of what is in [picture], which another developer may have stored. */
    virtual const char *store(int back, AHardwareBuffer *picture, const float *warps, int count, bool plain = false, float share = 1) = 0;
    /** The same as [store] for [Layout::P210], but into memory: every line's brightness, then every line's colours, outWidth values each. Waits for it. */
    virtual const char *read(int back, uint16_t *into) = 0;
    /** What [store] would show, only [width] x [height] and in the curve's colours: four bytes a pixel. */
    virtual const char *peek(int back, const float *warps, int count, int width, int height, uint8_t *into) = 0;
    /** For [reached]: all that the chip was given so far. */
    virtual cl::Event mark() = 0;
    /** Waits for a [mark], from any thread and once for each. False if the chip refused something. */
    virtual bool reached(cl::Event mark) = 0;
    /** The same as [store], but it makes what a ProRes clip needs, and waits for it. */
    virtual const char *pack(int back, const float *warps, int count, Coefficients &into) = 0;
};
