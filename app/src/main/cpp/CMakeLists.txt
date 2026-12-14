cmake_minimum_required(VERSION 3.22.1)
project(vocalload_separation)

add_library(vocalload_sep SHARED vocalload_sep.cpp)
find_library(log_lib log)
find_library(dl_lib dl)
target_link_libraries(vocalload_sep ${log_lib} ${dl_lib})
