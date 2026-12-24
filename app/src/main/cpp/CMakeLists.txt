cmake_minimum_required(VERSION 3.22.1)
project(gwt_engine C)

set(CMAKE_C_STANDARD 11)

add_library(gwt_engine SHARED
    jinterop.c
    fake_jni_table.c
    daemon_protocol.c
    daemon_candidates.c
    jni_bridge.c
)

# Fake libandroid, loaded instead of the system one by the patched engine
# libraries (their DT_NEEDED libandroid.so is rewritten to libandroi_.so).
add_library(androi_shim SHARED
    libandroid_shim.c
)
set_target_properties(androi_shim PROPERTIES OUTPUT_NAME androi_)
target_include_directories(gwt_engine PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(gwt_engine PRIVATE -O2 -fPIC)
target_link_libraries(gwt_engine PRIVATE dl log)
target_link_libraries(androi_shim PRIVATE log)
set_target_properties(gwt_engine PROPERTIES
    OUTPUT_NAME gwt_engine
)
