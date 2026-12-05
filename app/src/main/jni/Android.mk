LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := GenshinResolution
LOCAL_SRC_FILES := resolution_layer.cpp
LOCAL_CPPFLAGS := -std=c++17 -Wall -Wextra -fvisibility=hidden
LOCAL_LDLIBS := -llog -landroid
include $(BUILD_SHARED_LIBRARY)
