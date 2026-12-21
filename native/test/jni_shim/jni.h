// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

// A host stand-in for <jni.h>: only what android/library/src/main/cpp/uac_jni.cpp calls, over plain heap
// objects, so the file can be compiled into a host test and its ring driven without a Java runtime.
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

#define JNIEXPORT
#define JNICALL

typedef int32_t jint;
typedef int64_t jlong;
typedef int8_t jbyte;
typedef uint8_t jboolean;
typedef jint jsize;
#define JNI_ABORT 2

struct _jobject {
    virtual ~_jobject() = default;
};
typedef _jobject* jobject;
typedef jobject jclass;

struct _jarray : _jobject {};
typedef _jarray* jarray;

struct _jintArray : _jarray {
    std::vector<jint> values;
};
typedef _jintArray* jintArray;

struct _jlongArray : _jarray {
    std::vector<jlong> values;
};
typedef _jlongArray* jlongArray;

struct _jbyteArray : _jarray {
    std::vector<jbyte> values;
};
typedef _jbyteArray* jbyteArray;

// What NewDirectByteBuffer hands back: the address and capacity it was given.
struct _jbyteBuffer : _jobject {
    void* address = nullptr;
    jlong capacity = 0;
};

struct JNIEnv {
    jlongArray NewLongArray(jsize length) {
        auto* a = new _jlongArray();
        a->values.assign(static_cast<size_t>(length), 0);
        return a;
    }
    void SetLongArrayRegion(jlongArray a, jsize start, jsize len, const jlong* buf) {
        for (jsize i = 0; i < len; i++) a->values[static_cast<size_t>(start + i)] = buf[i];
    }
    jsize GetArrayLength(jarray a) {
        if (auto* l = dynamic_cast<_jlongArray*>(a)) return static_cast<jsize>(l->values.size());
        if (auto* b = dynamic_cast<_jbyteArray*>(a)) return static_cast<jsize>(b->values.size());
        return static_cast<jsize>(static_cast<_jintArray*>(a)->values.size());
    }
    void GetIntArrayRegion(jintArray a, jsize start, jsize len, jint* buf) {
        for (jsize i = 0; i < len; i++) buf[i] = a->values[static_cast<size_t>(start + i)];
    }
    // The elements in place; the mode (JNI_ABORT: discard changes) makes no difference over plain heap storage.
    jbyte* GetByteArrayElements(jbyteArray a, jboolean* is_copy) {
        if (is_copy != nullptr) *is_copy = 0;
        return a->values.data();
    }
    void ReleaseByteArrayElements(jbyteArray, jbyte*, jint) {}
    jobject NewDirectByteBuffer(void* address, jlong capacity) {
        auto* b = new _jbyteBuffer();
        b->address = address;
        b->capacity = capacity;
        return b;
    }
};
