cmake_minimum_required(VERSION 3.22.1)
project(camport_uvc C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

add_library(camport_uvc SHARED uvc_isoc.c)

find_library(android-log log)
target_link_libraries(camport_uvc PRIVATE ${android-log})
