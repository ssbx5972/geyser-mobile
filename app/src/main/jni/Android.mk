LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := jvmbridge
LOCAL_SRC_FILES := jvmbridge.c
LOCAL_LDLIBS := -llog -ldl
LOCAL_CFLAGS := -O2 -fPIE
include $(BUILD_SHARED_LIBRARY)
