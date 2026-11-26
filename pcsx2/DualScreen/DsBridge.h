// SPDX-FileCopyrightText: 2026 ARMSX2 Contributors
// SPDX-License-Identifier: GPL-3.0+

// Glue between the emulator and the dual-screen sampler (DsSampler.h).
//
// A frontend compiles a game profile into a program, installs it here, and reads the telemetry
// block the CPU thread fills once per vsync. With no program installed the cost is one relaxed
// atomic load per vsync.
//
// Thread rules
//   Any thread:  InstallProgram, Uninstall, SetWritesEnabled, PushCommand (one thread at a time).
//   CPU thread:  OnVSync, OnStateLoaded.
//   One reader:  Latest, PollEvents and the slot pointers belong to a single thread, the HUD's.

#pragma once

#include "DualScreen/DsbLayout.h"

#include <cstddef>
#include <cstdint>
#include <string>

namespace DualScreen
{
	/// Validates and queues a compiled program. The CPU thread adopts it at its next vsync.
	bool InstallProgram(const uint8_t* data, size_t size, std::string* error);
	/// Stops sampling at the next vsync.
	void Uninstall();

	/// Memory-write actions are refused unless this is on. Off by default.
	void SetWritesEnabled(bool enabled);

	/// Called from VMManager::Internal::VSyncOnCPUThread.
	void OnVSync(uint32_t current_crc, uint32_t elf_text_start, uint32_t elf_text_size);
	/// Called after a save state has replaced the guest.
	void OnStateLoaded();

	/// The process-lifetime telemetry block.
	dsb::Block& GetBlock();
	/// Index (0..2) of the newest complete state slot, or -1 if nothing new. Reader thread only.
	int Latest();
	/// Copies up to max pending events into out. Reader thread only.
	uint32_t PollEvents(dsb::Event* out, uint32_t max);
	/// Queues a write command. False when the queue is full.
	bool PushCommand(const dsb::Command& command);
} // namespace DualScreen
