// SPDX-FileCopyrightText: 2026 ARMSX2 Contributors
// SPDX-License-Identifier: GPL-3.0+

// JNI surface of the second-screen game HUD (com.armsx2.dualscreen). All of the work is in the
// core's DualScreen module; this file only moves bytes across the boundary.
//
// dsLatest, dsPollEvents and the slot buffers belong to ONE thread on the Java side (the UI
// thread, where the HUD draws). Nothing here is called from the CPU thread.

#include <jni.h>

#include "pcsx2/DualScreen/DsBridge.h"

#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

extern "C" JNIEXPORT jstring JNICALL
Java_kr_co_iefriends_pcsx2_NativeApp_dsInstallProgram(JNIEnv* env, jclass, jbyteArray program)
{
	if (!program)
		return env->NewStringUTF("no program");
	const jsize n = env->GetArrayLength(program);
	std::vector<uint8_t> bytes(static_cast<size_t>(n));
	if (n > 0)
		env->GetByteArrayRegion(program, 0, n, reinterpret_cast<jbyte*>(bytes.data()));
	std::string error;
	if (DualScreen::InstallProgram(bytes.data(), bytes.size(), &error))
		return nullptr;
	return env->NewStringUTF(error.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_kr_co_iefriends_pcsx2_NativeApp_dsUninstall(JNIEnv*, jclass)
{
	DualScreen::Uninstall();
}

extern "C" JNIEXPORT void JNICALL
Java_kr_co_iefriends_pcsx2_NativeApp_dsSetWritesEnabled(JNIEnv*, jclass, jboolean enabled)
{
	DualScreen::SetWritesEnabled(enabled == JNI_TRUE);
}

// A direct buffer over one of the three state slots. The block lives as long as the process, so
// the Java side asks once and keeps the three buffers.
extern "C" JNIEXPORT jobject JNICALL
Java_kr_co_iefriends_pcsx2_NativeApp_dsSlot(JNIEnv* env, jclass, jint index)
{
	if (index < 0 || index > 2)
		return nullptr;
	dsb::StateBlock& slot = DualScreen::GetBlock().state.slot[index];
	return env->NewDirectByteBuffer(&slot, static_cast<jlong>(sizeof(dsb::StateBlock)));
}

extern "C" JNIEXPORT jint JNICALL
Java_kr_co_iefriends_pcsx2_NativeApp_dsLatest(JNIEnv*, jclass)
{
	return DualScreen::Latest();
}

// Copies pending events into a direct buffer as 16-byte little-endian records
// (u16 channel, u16 kind, u32 frame, u32 a, u32 b) and returns how many.
extern "C" JNIEXPORT jint JNICALL
Java_kr_co_iefriends_pcsx2_NativeApp_dsPollEvents(JNIEnv* env, jclass, jobject buffer)
{
	if (!buffer)
		return 0;
	void* out = env->GetDirectBufferAddress(buffer);
	const jlong capacity = env->GetDirectBufferCapacity(buffer);
	if (!out || capacity < static_cast<jlong>(sizeof(dsb::Event)))
		return 0;
	dsb::Event events[64];
	jlong max = capacity / static_cast<jlong>(sizeof(dsb::Event));
	if (max > 64)
		max = 64;
	const uint32_t n = DualScreen::PollEvents(events, static_cast<uint32_t>(max));
	std::memcpy(out, events, n * sizeof(dsb::Event));
	return static_cast<jint>(n);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_kr_co_iefriends_pcsx2_NativeApp_dsPushWrite(JNIEnv*, jclass, jint action, jint arg, jint nonce, jint epoch)
{
	dsb::Command c{};
	c.action = static_cast<uint16_t>(action);
	c.arg = arg;
	c.nonce = static_cast<uint32_t>(nonce);
	c.epoch = static_cast<uint32_t>(epoch);
	return DualScreen::PushCommand(c) ? JNI_TRUE : JNI_FALSE;
}
