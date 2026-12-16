LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := huntvideo
LOCAL_SRC_FILES := fmdemod.c usbrx.c
# -O3 last so it also wins in debug variants (AGP passes NDK_DEBUG=1 -> -O0 otherwise): this is the 20 Msps hot path.
LOCAL_CFLAGS := -std=c11 -Wall -O3 -ffast-math -fno-math-errno
LOCAL_LDLIBS := -lm
include $(BUILD_SHARED_LIBRARY)
