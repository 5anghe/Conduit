cmake_minimum_required(VERSION 3.18)
project(concord_jni LANGUAGES CXX)

add_library(concord_jni SHARED core_rpc.cpp)
target_compile_features(concord_jni PRIVATE cxx_std_17)
target_compile_options(concord_jni PRIVATE -Wall -Wextra -Werror)
target_link_libraries(concord_jni PRIVATE dl)
