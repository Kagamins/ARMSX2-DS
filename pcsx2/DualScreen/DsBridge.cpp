// SPDX-FileCopyrightText: 2026 ARMSX2 Contributors
// SPDX-License-Identifier: GPL-3.0+

#include "DualScreen/DsBridge.h"
#include "DualScreen/DsSampler.h"

#include "Achievements.h"
#include "Memory.h"
#include "MemoryTypes.h"
#include "vtlb.h"

#include <atomic>
#include <chrono>
#include <memory>

namespace DualScreen
{
	namespace
	{
		dsb::Block s_block;
		dsb::MailboxReader s_reader{&s_block.state};

		// A program waiting for the CPU thread. Whoever exchanges a pointer out of here owns it.
		std::atomic<Program*> s_pending{nullptr};
		std::atomic<bool> s_writes_enabled{false};

		// CPU thread only.
		Sampler s_sampler;
		bool s_sampler_has_block = false;

		bool WriteGuest(uint32_t va, uint32_t value, uint8_t size)
		{
			// The same path cheats take, so page protection and recompiler invalidation hold.
			switch (size)
			{
				case 1:
					vtlb_memWrite<mem8_t>(va, static_cast<mem8_t>(value));
					return true;
				case 2:
					vtlb_memWrite<mem16_t>(va, static_cast<mem16_t>(value));
					return true;
				case 4:
					vtlb_memWrite<mem32_t>(va, static_cast<mem32_t>(value));
					return true;
				default:
					return false;
			}
		}
	} // namespace

	bool InstallProgram(const uint8_t* data, size_t size, std::string* error)
	{
		const char* why = nullptr;
		std::unique_ptr<Program> p = Program::Parse(data, size, &why);
		if (!p)
		{
			if (error)
				*error = why ? why : "invalid program";
			return false;
		}
		delete s_pending.exchange(p.release(), std::memory_order_acq_rel);
		return true;
	}

	void Uninstall()
	{
		auto p = std::make_unique<Program>();
		p->empty = true;
		delete s_pending.exchange(p.release(), std::memory_order_acq_rel);
	}

	void SetWritesEnabled(bool enabled)
	{
		s_writes_enabled.store(enabled, std::memory_order_relaxed);
	}

	void OnVSync(uint32_t current_crc, uint32_t elf_text_start, uint32_t elf_text_size)
	{
		if (s_pending.load(std::memory_order_relaxed)) [[unlikely]]
		{
			if (!s_sampler_has_block)
			{
				s_sampler.SetBlock(&s_block);
				s_sampler_has_block = true;
			}
			s_sampler.Install(std::unique_ptr<Program>(s_pending.exchange(nullptr, std::memory_order_acq_rel)));
		}
		if (!s_sampler.Active())
			return;
		if (!eeMem)
			return;

		Env env;
		env.mem = {eeMem->Main, eeMem->Scratch, Ps2MemSize::ExposedRam};
		env.crc = current_crc;
		env.text_start = elf_text_start;
		env.text_size = elf_text_size;
		env.writes_allowed = s_writes_enabled.load(std::memory_order_relaxed) && !Achievements::IsHardcoreModeActive();
		env.write = &WriteGuest;
		env.now_ns = static_cast<uint64_t>(
			std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch())
				.count());
		s_sampler.OnVBlank(env);
	}

	void OnStateLoaded()
	{
		s_sampler.OnStateLoaded();
	}

	dsb::Block& GetBlock()
	{
		return s_block;
	}

	int Latest()
	{
		return s_reader.latest();
	}

	uint32_t PollEvents(dsb::Event* out, uint32_t max)
	{
		uint32_t n = 0;
		while (n < max && s_block.events.pop(out[n]))
			++n;
		return n;
	}

	bool PushCommand(const dsb::Command& command)
	{
		return s_block.commands.push(command);
	}
} // namespace DualScreen
