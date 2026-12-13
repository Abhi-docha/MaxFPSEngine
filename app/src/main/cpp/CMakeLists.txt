cmake_minimum_required(VERSION 3.22.1)
project("maxfps_core")

add_library(maxfps_core SHARED native_engine.cpp)

find_library(log-lib log)
target_link_libraries(maxfps_core ${log-lib})
