cmake_minimum_required(VERSION 3.22.1)
project("sheetnative")

add_library(sheetnative SHARED native-lib.cpp)

find_library(log-lib log)
target_link_libraries(sheetnative ${log-lib})
