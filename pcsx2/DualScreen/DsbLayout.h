// SPDX-FileCopyrightText: 2026 ARMSX2 Contributors
// SPDX-License-Identifier: GPL-3.0+

// Layout of the dual-screen telemetry block (ABI 1): a wait-free latest-value mailbox for game
// state, a ring of events from the publisher and a ring of commands to it.
//
// The publisher is the emulator's CPU thread (DsSampler.h). The reader is the second-screen HUD.
// Nothing in here knows about the emulator, so the same block can be shared with another process.

#pragma once

#include <atomic>
#include <bit>
#include <cstdint>
#include <cstring>

namespace dsb
{
	static_assert(std::endian::native == std::endian::little);
	static_assert(std::atomic<uint32_t>::is_always_lock_free);
	static_assert(std::atomic<uint8_t>::is_always_lock_free);

	inline constexpr uint32_t kMaxChannels = 256;
	inline constexpr uint32_t kPayload = 4096;

	struct alignas(64) StateBlock
	{
		uint32_t frame; // publisher frame counter
		uint32_t flags; // the tag of the program that published this state (DsSampler.h)
		uint64_t epoch; // bumps when a program is installed and when a save state loads
		uint64_t valid[kMaxChannels / 64]; // one bit per channel: the value in payload is live
		uint8_t payload[kPayload];
	};
	static_assert(sizeof(StateBlock) == 4160);

	// Wait-free latest-value hand-off (a triple buffer). {writer, ready, reader} is always a
	// permutation of {0,1,2}, and a slot is only touched by the side that holds its index.
	struct alignas(64) Mailbox
	{
		static constexpr uint8_t kFresh = 4;
		std::atomic<uint8_t> ready{1};
		StateBlock slot[3];
	};

	class MailboxWriter // publisher side, one thread
	{
	public:
		explicit MailboxWriter(Mailbox* m = nullptr)
			: m_(m)
		{
		}

		bool publish(const StateBlock& staged) noexcept
		{
			std::memcpy(&m_->slot[w_], &staged, sizeof(staged));
			const uint8_t got =
				m_->ready.exchange(static_cast<uint8_t>(w_ | Mailbox::kFresh), std::memory_order_acq_rel) & 3;
			if (got > 2)
				return false; // the block was corrupted
			w_ = got;
			return true;
		}

	private:
		Mailbox* m_;
		uint8_t w_ = 0;
	};

	class MailboxReader // reader side, one thread
	{
	public:
		explicit MailboxReader(Mailbox* m = nullptr)
			: m_(m)
		{
		}

		// Index of the newest complete slot, or -1 if nothing new since the last call.
		int latest() noexcept
		{
			if (!(m_->ready.load(std::memory_order_relaxed) & Mailbox::kFresh))
				return -1;
			const uint8_t got = m_->ready.exchange(r_, std::memory_order_acq_rel) & 3;
			if (got > 2)
				return -1;
			r_ = got;
			return r_;
		}

	private:
		Mailbox* m_;
		uint8_t r_ = 2;
	};

	template <class T, uint32_t N> // N is a power of two
	struct SpscRing
	{
		alignas(64) std::atomic<uint32_t> head{0}; // written by the consumer
		alignas(64) std::atomic<uint32_t> tail{0}; // written by the producer
		T buf[N];

		bool push(const T& v) noexcept
		{
			const uint32_t t = tail.load(std::memory_order_relaxed);
			if (t - head.load(std::memory_order_acquire) >= N)
				return false; // full: the record is dropped
			buf[t & (N - 1)] = v;
			tail.store(t + 1, std::memory_order_release);
			return true;
		}

		bool pop(T& out) noexcept
		{
			const uint32_t h = head.load(std::memory_order_relaxed);
			if (h == tail.load(std::memory_order_acquire))
				return false;
			out = buf[h & (N - 1)];
			head.store(h + 1, std::memory_order_release);
			return true;
		}
	};

	enum EventKind : uint16_t
	{
		kEventChange = 0, // channel changed: a = new value (first four bytes)
		kEventEpoch = 1, // a = low 32 bits of the new epoch
		kEventCommandResult = 2, // channel = action id, a = nonce, b = result code (0 = applied)
	};

	struct Event
	{
		uint16_t channel, kind;
		uint32_t frame, a, b;
	};

	struct Command
	{
		uint16_t action, flags;
		int32_t arg;
		uint32_t nonce, epoch; // epoch: low 32 bits of the epoch the command was issued against
	};
	static_assert(sizeof(Event) == 16 && sizeof(Command) == 16);

	struct Block
	{
		Mailbox state;
		SpscRing<Event, 256> events; // publisher -> reader
		SpscRing<Command, 64> commands; // reader -> publisher
	};
} // namespace dsb
