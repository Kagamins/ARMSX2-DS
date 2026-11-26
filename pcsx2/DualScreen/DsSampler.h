// SPDX-FileCopyrightText: 2026 ARMSX2 Contributors
// SPDX-License-Identifier: GPL-3.0+

// The dual-screen sampler: a small watch program that runs on the CPU thread once per vsync,
// copies the game values a profile names into a telemetry block (DsbLayout.h) and applies the
// few guarded memory writes a profile declares.
//
// It depends on nothing in the emulator. DsBridge.cpp gives it the memory view, the game's CRC
// and a function to write guest memory; a test gives it a byte array.
//
// Rules for everything reachable from Sampler::OnVBlank: no locks, no allocation, no blocking
// calls. It runs inside the vsync path of the CPU thread.

#pragma once

#include "DualScreen/DsbLayout.h"
#include "DualScreen/EeReader.h"

#include <array>
#include <cstdint>
#include <cstring>
#include <memory>
#include <vector>

namespace DualScreen
{
	inline constexpr uint32_t kProgramMagic = 0x31505344; // "DSP1"
	inline constexpr uint16_t kProgramVersion = 1;
	inline constexpr uint32_t kMaxAnchors = 32;
	inline constexpr uint32_t kMaxWatches = 256;
	inline constexpr uint32_t kMaxActions = 64;
	inline constexpr uint8_t kNoAnchor = 0xFF;
	inline constexpr uint16_t kNoCondition = 0xFFFF;
	inline constexpr int kMaxCommandsPerVBlank = 4;

	// Result codes of a write command, reported in an event (dsb::kEventCommandResult).
	enum WriteResult : uint32_t
	{
		kWriteApplied = 0,
		kWriteDisabled = 1, // writes are off, or hardcore achievements are on
		kWriteUnknownAction = 2,
		kWriteStaleEpoch = 3, // issued before a save state loaded or the profile changed
		kWriteConditionFailed = 4,
		kWriteUnresolved = 5, // the pointer chain or its guard failed this frame
		kWriteOutOfRange = 6, // target is not user RAM
		kWriteCodeSegment = 7, // target is inside the executable's code
		kWriteBadArgument = 8,
		kWriteRateLimited = 9,
		kWriteFailed = 10,
		kWriteWrongGame = 11,
	};

	struct Anchor // a resolved object pointer shared by many watches
	{
		ee::Chain chain;
		bool has_guard; // a known value inside the object, usually its vtable pointer, must match
		int32_t guard_off;
		uint32_t guard_value;
	};

	struct Watch
	{
		uint8_t anchor; // index into anchors, kNoAnchor = absolute address
		bool event_on_change;
		uint16_t channel, dst, size; // channel index; offset and size in StateBlock::payload
		int32_t offset; // from the anchor, or the absolute address
	};

	struct WriteAction
	{
		uint16_t id;
		uint8_t anchor;
		uint8_t size; // 1, 2 or 4 bytes
		int32_t offset;
		int32_t min, max; // inclusive bounds on the argument
		uint16_t cond_dst; // payload offset of the condition's channel, kNoCondition = none
		uint8_t cond_size;
		uint8_t max_per_sec;
		uint16_t cond_channel;
		int32_t cond_value;
	};

	struct Program
	{
		bool empty = false; // an uninstall request
		uint32_t crc = 0; // the game this program was compiled for, 0 = any
		uint32_t divider = 1; // sample every Nth vsync
		uint32_t max_hz = 60; // and never more often than this in real time
		uint32_t tag = 0; // chosen by the installer, stamped on every state this program publishes
		std::vector<Anchor> anchors;
		std::vector<Watch> watches;
		std::vector<WriteAction> actions;

		// Parses and validates a compiled program; the byte layout is documented further down.
		// Returns null and sets *error on any inconsistency.
		static std::unique_ptr<Program> Parse(const uint8_t* data, size_t size, const char** error);
	};

	using WriteFn = bool (*)(uint32_t va, uint32_t value, uint8_t size);

	struct Env
	{
		ee::View mem;
		uint32_t crc; // of the running game
		uint32_t text_start, text_size; // the executable's code segment, never written
		bool writes_allowed;
		WriteFn write;
		uint64_t now_ns; // monotonic
	};

	class Sampler
	{
	public:
		void SetBlock(dsb::Block* block) noexcept
		{
			block_ = block;
			writer_ = dsb::MailboxWriter(block ? &block->state : nullptr);
		}

		bool Active() const noexcept { return prog_ != nullptr; }
		uint64_t Epoch() const noexcept { return epoch_; }

		// CPU thread. Takes a new program (or an empty one, to stop). May free the old one.
		void Install(std::unique_ptr<Program> p) noexcept
		{
			prog_ = (p && !p->empty) ? std::move(p) : nullptr;
			Reset();
		}

		// CPU thread. The guest was replaced wholesale: nothing sampled before describes it.
		void OnStateLoaded() noexcept
		{
			if (prog_)
				Reset();
		}

		// CPU thread, once per vsync.
		void OnVBlank(const Env& env) noexcept
		{
			if (!prog_ || !block_)
				return;
			++frame_;

			const Program& p = *prog_;
			if (p.crc != 0 && p.crc != env.crc)
			{
				RejectCommands(kWriteWrongGame);
				return;
			}
			if (frame_ % p.divider != 0)
				return;
			if (env.now_ns - last_sample_ns_ < min_interval_ns_)
				return;
			last_sample_ns_ = env.now_ns;

			staged_.frame = frame_;
			staged_.flags = p.tag;
			staged_.epoch = epoch_;
			if (epoch_event_pending_)
			{
				epoch_event_pending_ = false;
				block_->events.push({0, dsb::kEventEpoch, frame_, static_cast<uint32_t>(epoch_), 0});
			}

			uint32_t base[kMaxAnchors];
			uint32_t ok = 0;
			for (size_t i = 0; i < p.anchors.size(); ++i)
			{
				const Anchor& a = p.anchors[i];
				uint32_t guard;
				if (!ee::resolve(env.mem, a.chain, base[i]))
					continue;
				if (a.has_guard &&
					(!ee::read(env.mem, base[i] + static_cast<uint32_t>(a.guard_off), guard) || guard != a.guard_value))
					continue;
				ok |= 1u << i;
			}

			for (const Watch& w : p.watches)
			{
				const bool live = w.anchor == kNoAnchor || ((ok >> w.anchor) & 1u);
				const uint32_t va = static_cast<uint32_t>(w.offset) + (w.anchor == kNoAnchor ? 0u : base[w.anchor]);
				const uint8_t* src = live ? ee::translate(env.mem, va, w.size) : nullptr;
				uint8_t* dst = staged_.payload + w.dst;
				uint64_t& word = staged_.valid[w.channel / 64];
				const uint64_t bit = 1ull << (w.channel % 64);
				if (!src)
				{
					word &= ~bit;
					continue;
				}
				if (w.event_on_change && (word & bit) && std::memcmp(dst, src, w.size) != 0)
				{
					uint32_t now = 0;
					std::memcpy(&now, src, w.size < 4 ? w.size : 4);
					block_->events.push({w.channel, dsb::kEventChange, frame_, now, 0});
				}
				std::memcpy(dst, src, w.size);
				word |= bit;
			}

			if (!writer_.publish(staged_))
			{
				prog_ = nullptr;
				return;
			}

			dsb::Command c;
			for (int i = 0; i < kMaxCommandsPerVBlank && block_->commands.pop(c); ++i)
			{
				const uint32_t result = Apply(c, env, base, ok);
				block_->events.push({c.action, dsb::kEventCommandResult, frame_, c.nonce, result});
			}
		}

	private:
		void Reset() noexcept
		{
			staged_ = {};
			++epoch_;
			epoch_event_pending_ = true;
			last_sample_ns_ = 0;
			last_write_ns_.fill(0);
			min_interval_ns_ = prog_ ? 900'000'000ull / prog_->max_hz : 0; // 10% slack against jitter
			// Commands issued against the old world are dropped here, not applied to the new one.
			if (block_)
			{
				dsb::Command c;
				for (int i = 0; i < 64 && block_->commands.pop(c); ++i)
				{
				}
			}
		}

		void RejectCommands(uint32_t reason) noexcept
		{
			dsb::Command c;
			for (int i = 0; i < kMaxCommandsPerVBlank && block_->commands.pop(c); ++i)
				block_->events.push({c.action, dsb::kEventCommandResult, frame_, c.nonce, reason});
		}

		uint32_t Apply(const dsb::Command& c, const Env& env, const uint32_t* base, uint32_t ok) noexcept
		{
			if (!env.writes_allowed || !env.write)
				return kWriteDisabled;

			const Program& p = *prog_;
			size_t index = 0;
			for (; index < p.actions.size(); ++index)
			{
				if (p.actions[index].id == c.action)
					break;
			}
			if (index == p.actions.size())
				return kWriteUnknownAction;
			const WriteAction& a = p.actions[index];

			if (c.epoch != static_cast<uint32_t>(epoch_))
				return kWriteStaleEpoch;

			if (a.cond_dst != kNoCondition)
			{
				if (!((staged_.valid[a.cond_channel / 64] >> (a.cond_channel % 64)) & 1u))
					return kWriteConditionFailed;
				uint32_t have = 0, want = 0;
				std::memcpy(&have, staged_.payload + a.cond_dst, a.cond_size);
				std::memcpy(&want, &a.cond_value, a.cond_size);
				if (have != want)
					return kWriteConditionFailed;
			}

			if (a.anchor != kNoAnchor && !((ok >> a.anchor) & 1u))
				return kWriteUnresolved;
			const uint32_t va = static_cast<uint32_t>(a.offset) + (a.anchor == kNoAnchor ? 0u : base[a.anchor]);

			// Main RAM only: the scratchpad holds no game objects worth a profile's write.
			uint32_t pa;
			if (!ee::physical(env.mem, va, a.size, pa))
				return kWriteOutOfRange;
			if (env.text_size != 0)
			{
				const uint32_t text = env.text_start & 0x0FFF'FFFF;
				if (pa + a.size > text && pa < text + env.text_size)
					return kWriteCodeSegment;
			}

			if (c.arg < a.min || c.arg > a.max)
				return kWriteBadArgument;

			const uint64_t gap = 1'000'000'000ull / a.max_per_sec;
			if (last_write_ns_[index] != 0 && env.now_ns - last_write_ns_[index] < gap)
				return kWriteRateLimited;

			if (!env.write(va, static_cast<uint32_t>(c.arg), a.size))
				return kWriteFailed;
			last_write_ns_[index] = env.now_ns;
			return kWriteApplied;
		}

		std::unique_ptr<Program> prog_;
		dsb::Block* block_ = nullptr;
		dsb::MailboxWriter writer_;
		dsb::StateBlock staged_{};
		uint64_t epoch_ = 0;
		uint32_t frame_ = 0;
		bool epoch_event_pending_ = false;
		uint64_t last_sample_ns_ = 0;
		uint64_t min_interval_ns_ = 0;
		std::array<uint64_t, kMaxActions> last_write_ns_{};
	};

	// ---- Compiled program layout -------------------------------------------------------------
	//
	// Little-endian, no padding beyond what is listed. Written by DsProfile.kt.
	//
	//   header, 24 bytes:  u32 magic "DSP1"   u16 version   u16 n_anchors   u16 n_watches
	//                      u16 n_actions      u16 divider   u16 max_hz      u32 crc   u32 tag
	//   anchor, 40 bytes:  u32 base   u8 depth   u8 has_guard   u16 reserved   i32 off[6]
	//                      i32 guard_off   u32 guard_value
	//   watch, 12 bytes:   u8 anchor   u8 flags (bit 0: event on change)   u16 channel   u16 dst
	//                      u16 size    i32 offset
	//   action, 28 bytes:  u16 id   u8 anchor   u8 size   i32 offset   i32 min   i32 max
	//                      u16 cond_dst   u8 cond_size   u8 max_per_sec   u16 cond_channel
	//                      u16 reserved   i32 cond_value

	namespace detail
	{
		class Cursor
		{
		public:
			Cursor(const uint8_t* p, size_t n)
				: p_(p)
				, n_(n)
			{
			}

			template <class T>
			T take() noexcept
			{
				T v{};
				if (n_ >= sizeof(T))
				{
					std::memcpy(&v, p_, sizeof(T));
					p_ += sizeof(T);
					n_ -= sizeof(T);
				}
				else
				{
					n_ = 0;
					short_ = true;
				}
				return v;
			}

			bool ran_short() const noexcept { return short_; }
			size_t left() const noexcept { return n_; }

		private:
			const uint8_t* p_;
			size_t n_;
			bool short_ = false;
		};
	} // namespace detail

	inline std::unique_ptr<Program> Program::Parse(const uint8_t* data, size_t size, const char** error)
	{
		const char* dummy;
		if (!error)
			error = &dummy;
		*error = nullptr;
		const auto fail = [&](const char* why) -> std::unique_ptr<Program> {
			*error = why;
			return nullptr;
		};

		detail::Cursor c(data, size);
		if (c.take<uint32_t>() != kProgramMagic)
			return fail("not a dual-screen program");
		if (c.take<uint16_t>() != kProgramVersion)
			return fail("unsupported program version");
		const uint32_t n_anchors = c.take<uint16_t>();
		const uint32_t n_watches = c.take<uint16_t>();
		const uint32_t n_actions = c.take<uint16_t>();
		auto p = std::make_unique<Program>();
		p->divider = c.take<uint16_t>();
		p->max_hz = c.take<uint16_t>();
		p->crc = c.take<uint32_t>();
		p->tag = c.take<uint32_t>();

		if (n_anchors > kMaxAnchors || n_watches > kMaxWatches || n_actions > kMaxActions)
			return fail("too many anchors, watches or actions");
		if (c.left() != n_anchors * 40u + n_watches * 12u + n_actions * 28u)
			return fail("program size does not match its counts");
		if (p->divider < 1 || p->divider > 60 || p->max_hz < 1 || p->max_hz > 240)
			return fail("sample rate out of range");

		const auto anchor_ok = [&](uint8_t a) { return a == kNoAnchor || a < n_anchors; };

		p->anchors.resize(n_anchors);
		for (Anchor& a : p->anchors)
		{
			a.chain.base = c.take<uint32_t>();
			a.chain.depth = c.take<uint8_t>();
			a.has_guard = c.take<uint8_t>() != 0;
			c.take<uint16_t>();
			for (int32_t& off : a.chain.off)
				off = c.take<int32_t>();
			a.guard_off = c.take<int32_t>();
			a.guard_value = c.take<uint32_t>();
			if (a.chain.depth > ee::kMaxChainDepth)
				return fail("pointer chain too deep");
		}

		p->watches.resize(n_watches);
		for (Watch& w : p->watches)
		{
			w.anchor = c.take<uint8_t>();
			w.event_on_change = (c.take<uint8_t>() & 1u) != 0;
			w.channel = c.take<uint16_t>();
			w.dst = c.take<uint16_t>();
			w.size = c.take<uint16_t>();
			w.offset = c.take<int32_t>();
			if (!anchor_ok(w.anchor))
				return fail("watch names a missing anchor");
			if (w.channel >= dsb::kMaxChannels)
				return fail("channel index out of range");
			if (w.size == 0 || w.dst > dsb::kPayload || w.size > dsb::kPayload - w.dst)
				return fail("watch does not fit the payload");
		}

		p->actions.resize(n_actions);
		for (WriteAction& a : p->actions)
		{
			a.id = c.take<uint16_t>();
			a.anchor = c.take<uint8_t>();
			a.size = c.take<uint8_t>();
			a.offset = c.take<int32_t>();
			a.min = c.take<int32_t>();
			a.max = c.take<int32_t>();
			a.cond_dst = c.take<uint16_t>();
			a.cond_size = c.take<uint8_t>();
			a.max_per_sec = c.take<uint8_t>();
			a.cond_channel = c.take<uint16_t>();
			c.take<uint16_t>();
			a.cond_value = c.take<int32_t>();
			if (!anchor_ok(a.anchor))
				return fail("action names a missing anchor");
			if (a.size != 1 && a.size != 2 && a.size != 4)
				return fail("action width must be 1, 2 or 4 bytes");
			if (a.min > a.max || a.max_per_sec == 0)
				return fail("action bounds or rate are invalid");
			if (a.cond_dst != kNoCondition)
			{
				if (a.cond_size != 1 && a.cond_size != 2 && a.cond_size != 4)
					return fail("condition width must be 1, 2 or 4 bytes");
				if (a.cond_channel >= dsb::kMaxChannels || a.cond_dst > dsb::kPayload - a.cond_size)
					return fail("condition does not fit the payload");
			}
		}

		if (c.ran_short())
			return fail("program is truncated");
		return p;
	}
} // namespace DualScreen
