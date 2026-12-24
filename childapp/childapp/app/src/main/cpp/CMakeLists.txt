cmake_minimum_required(VERSION 3.22.1)
project("server_config")

add_library(server_config SHARED server_config.cpp)

target_compile_features(server_config PRIVATE cxx_std_17)
target_compile_options(server_config PRIVATE -fvisibility=hidden -fno-exceptions -fno-rtti)
