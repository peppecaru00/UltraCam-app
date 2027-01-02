cmake_minimum_required(VERSION 3.22.1)
project(ultracam CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(ultracam SHARED dng_writer.cpp ucraw.cpp craw/DenseEncoder.cpp craw/DenseDecoder.cpp spreader.cpp resample.cpp hidden_codec.cpp developer.cpp clip.cpp player.cpp)
# Debug builds must still keep up with the sensor.
target_compile_options(ultracam PRIVATE -O3 -Wall -Wextra)
target_link_libraries(ultracam log android nativewindow)
