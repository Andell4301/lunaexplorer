include(ExternalProject)
find_program(MEDIA_MAKE NAMES gmake make REQUIRED)
find_program(MEDIA_SH NAMES sh REQUIRED)

if(NOT LUNA_MEDIA_SOURCE_CACHE)
    set(LUNA_MEDIA_SOURCE_CACHE "${CMAKE_BINARY_DIR}/media-sources")
endif()
file(MAKE_DIRECTORY "${LUNA_MEDIA_SOURCE_CACHE}")

function(media_source result file root url checksum)
    file(LOCK "${LUNA_MEDIA_SOURCE_CACHE}/${root}.lock" GUARD FUNCTION TIMEOUT 180)
    set(archive "${LUNA_MEDIA_SOURCE_CACHE}/${file}")
    set(marker "${LUNA_MEDIA_SOURCE_CACHE}/${root}/.luna-source-${checksum}")
    if(NOT EXISTS "${marker}")
        if(EXISTS "${archive}")
            file(SHA256 "${archive}" actual_checksum)
        endif()
        if(NOT actual_checksum STREQUAL checksum)
            file(DOWNLOAD "${url}" "${archive}" EXPECTED_HASH "SHA256=${checksum}"
                TLS_VERIFY ON INACTIVITY_TIMEOUT 30 TIMEOUT 180)
        endif()
        file(ARCHIVE_EXTRACT INPUT "${archive}" DESTINATION "${LUNA_MEDIA_SOURCE_CACHE}")
        file(TOUCH "${marker}")
    endif()
    set(${result} "${LUNA_MEDIA_SOURCE_CACHE}/${root}" PARENT_SCOPE)
endfunction()

media_source(ffmpeg_src ffmpeg-8.1.4.tar.xz ffmpeg-8.1.4
    https://ffmpeg.org/releases/ffmpeg-8.1.4.tar.xz
    8155bdaf6640bfcec206d543a152832d1737a225eb64edf7d9e4f912f0f04bac)
media_source(lame_src lame-3.100.tar.gz lame-3.100
    https://deb.debian.org/debian/pool/main/l/lame/lame_3.100.orig.tar.gz
    ddfe36cab873794038ae2c1210557ad34857a4b6bdc515785d1da9e175b1da1e)

set(lame_defaults "${lame_src}/libmp3lame/lame.c")
function(disable_lame_reports)
    file(LOCK "${LUNA_MEDIA_SOURCE_CACHE}/lame-3.100.lock" GUARD FUNCTION TIMEOUT 180)
    file(READ "${lame_defaults}" source)
    set(silent "${source}")
    foreach(report IN ITEMS debugf errorf msgf)
        set(original "gfp->report.${report} = &lame_report_def;")
        set(disabled "gfp->report.${report} = NULL;")
        string(FIND "${silent}" "${disabled}" existing)
        if(existing EQUAL -1)
            string(FIND "${silent}" "${original}" offset)
            if(offset EQUAL -1)
                message(FATAL_ERROR "Could not disable the LAME ${report} callback")
            endif()
            string(REPLACE "${original}" "${disabled}" silent "${silent}")
        endif()
    endforeach()
    set(notice "/* 2026-12-07: Luna Explorer disables default diagnostic callbacks. */")
    string(FIND "${silent}" "${notice}" existing)
    if(existing EQUAL -1)
        string(REPLACE "    gfp->report.debugf = NULL;" "    ${notice}\n    gfp->report.debugf = NULL;" silent "${silent}")
    endif()
    if(NOT silent STREQUAL source)
        file(WRITE "${lame_defaults}" "${silent}")
    endif()
endfunction()
disable_lame_reports()

set(media_dir "${CMAKE_CURRENT_BINARY_DIR}/media")
set(lame_install "${media_dir}/lame")
set(ffmpeg_install "${media_dir}/ffmpeg")
file(MAKE_DIRECTORY "${lame_install}/include" "${ffmpeg_install}/include")
set(media_cflags "-Os")
set(media_ldflags "-Wl,-z,max-page-size=16384")
set(media_cc "${CMAKE_C_COMPILER}")
set(media_cross)
set(lame_cross)
if(ANDROID)
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(media_arch aarch64)
        set(media_triple aarch64-linux-android)
    elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
        set(media_arch arm)
        set(media_triple armv7a-linux-androideabi)
        set(lame_host arm-linux-androideabi)
    elseif(ANDROID_ABI STREQUAL "x86_64")
        set(media_arch x86_64)
        set(media_triple x86_64-linux-android)
    elseif(ANDROID_ABI STREQUAL "x86")
        set(media_arch x86)
        set(media_triple i686-linux-android)
        # The 32-bit LPC assembly produces absolute relocations in the shared codec library.
        set(media_asm --disable-inline-asm)
    endif()
    if(NOT lame_host)
        set(lame_host "${media_triple}")
    endif()
    get_filename_component(media_toolchain "${CMAKE_C_COMPILER}" DIRECTORY)
    string(REGEX REPLACE "^android-" "" media_api "${ANDROID_PLATFORM}")
    set(media_cc "${media_toolchain}/${media_triple}${media_api}-clang")
    if(CMAKE_HOST_WIN32)
        string(APPEND media_cc ".cmd")
    endif()
    set(media_cross --enable-cross-compile --target-os=android "--arch=${media_arch}")
    set(lame_cross "--host=${lame_host}")
else()
    find_package(JNI REQUIRED)
endif()

set(lame_build "${media_dir}/lame-build")
set(lame_version_flags "libmp3lame_la_LDFLAGS=-avoid-version -no-undefined")
ExternalProject_Add(media_lame_build
    SOURCE_DIR "${lame_src}" BINARY_DIR "${lame_build}"
    CONFIGURE_COMMAND ${CMAKE_COMMAND} -E env "CC=${media_cc}" "AR=${CMAKE_AR}"
        "RANLIB=${CMAKE_RANLIB}" "STRIP=${CMAKE_STRIP}" "CFLAGS=${media_cflags}" "LDFLAGS=${media_ldflags}"
        "${MEDIA_SH}" "${lame_src}/configure" "--prefix=${lame_install}" ${lame_cross}
        --disable-static --enable-shared --disable-frontend --disable-decoder --disable-nasm --disable-gtktest
    BUILD_COMMAND "${MEDIA_MAKE}" -j2 "${lame_version_flags}"
    INSTALL_COMMAND "${MEDIA_MAKE}" "${lame_version_flags}" install
    BUILD_BYPRODUCTS "${lame_install}/lib/libmp3lame.so"
    LOG_CONFIGURE TRUE LOG_BUILD TRUE LOG_INSTALL TRUE)
ExternalProject_Add_Step(media_lame_build report_defaults
    DEPENDEES patch DEPENDERS configure DEPENDS "${lame_defaults}")

set(ffmpeg_build "${media_dir}/ffmpeg-build")
foreach(library IN ITEMS avformat avcodec swresample avutil)
    list(APPEND ffmpeg_outputs "${ffmpeg_install}/lib/lib${library}.so")
endforeach()
ExternalProject_Add(media_ffmpeg_build
    SOURCE_DIR "${ffmpeg_src}" BINARY_DIR "${ffmpeg_build}"
    DEPENDS media_lame_build
    CONFIGURE_COMMAND "${MEDIA_SH}" "${ffmpeg_src}/configure" "--prefix=${ffmpeg_install}"
        "--cc=${media_cc}" "--ar=${CMAKE_AR}" "--ranlib=${CMAKE_RANLIB}" "--strip=${CMAKE_STRIP}" ${media_cross} ${media_asm}
        "--extra-cflags=${media_cflags} -I${lame_install}/include"
        "--extra-ldflags=${media_ldflags} -L${lame_install}/lib"
        --disable-autodetect --disable-everything --disable-programs --disable-doc --disable-debug --disable-encoders
        --disable-network --disable-protocols --disable-devices --disable-avdevice --disable-hwaccels
        --disable-avfilter --disable-swscale --disable-x86asm --disable-static --enable-shared --enable-pic
        --enable-libmp3lame
        --enable-demuxer=aac,ac3,aiff,au,avi,eac3,flac,matroska,mov,mp3,mpegts,ogg,wav
        --enable-parser=aac,aac_latm,ac3,flac,mpegaudio,opus,vorbis
        --enable-decoder=aac,aac_latm,ac3,alac,dca,eac3,flac,mp2,mp3,opus,vorbis,pcm_f32be,pcm_f32le,pcm_f64be,pcm_f64le,pcm_s8,pcm_s16be,pcm_s16le,pcm_s24be,pcm_s24le,pcm_s32be,pcm_s32le,pcm_u8
        --enable-encoder=aac,flac,libmp3lame,pcm_f32le,pcm_f64le,pcm_s16le,pcm_s24le,pcm_s32le,pcm_u8
        --enable-muxer=flac,ipod,mp3,wav
        --enable-bsf=aac_adtstoasc,extract_extradata
    BUILD_COMMAND "${MEDIA_MAKE}" -j3
    INSTALL_COMMAND "${MEDIA_MAKE}" install
    BUILD_BYPRODUCTS ${ffmpeg_outputs}
    LOG_CONFIGURE TRUE LOG_BUILD TRUE LOG_INSTALL TRUE)

add_library(media_lame SHARED IMPORTED)
set_target_properties(media_lame PROPERTIES IMPORTED_LOCATION "${lame_install}/lib/libmp3lame.so")
add_dependencies(media_lame media_lame_build)
foreach(library IN ITEMS avformat avcodec swresample avutil)
    add_library(media_${library} SHARED IMPORTED)
    set_target_properties(media_${library} PROPERTIES IMPORTED_LOCATION "${ffmpeg_install}/lib/lib${library}.so")
    add_dependencies(media_${library} media_ffmpeg_build)
endforeach()
add_library(luna_audio SHARED audio_conversion.c)
target_compile_definitions(luna_audio PRIVATE _FILE_OFFSET_BITS=64)
target_compile_options(luna_audio PRIVATE -Wall -Wextra -Werror)
target_include_directories(luna_audio PRIVATE "${ffmpeg_install}/include" ${JNI_INCLUDE_DIRS})
target_link_options(luna_audio PRIVATE "${media_ldflags}")
target_link_libraries(luna_audio PRIVATE media_avformat media_avcodec media_swresample media_avutil media_lame)
