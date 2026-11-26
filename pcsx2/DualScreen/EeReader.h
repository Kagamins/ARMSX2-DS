// SPDX-FileCopyrightText: 2026 ARMSX2 Contributors
// SPDX-License-Identifier: GPL-3.0+

// Bounds-checked reads of EE memory through host pointers, and pointer-chain resolution.
// No TLB walk and no handlers: an address that is not plain RAM or scratchpad reads as "absent".

#pragma once

#include <cstdint>
#include <cstring>
#include <type_traits>

namespace ee
{
	inline constexpr uint32_t kUserBase = 0x0010'0000; // the kernel lives below this
	inline constexpr uint32_t kScratchBase = 0x7000'0000;
	inline constexpr uint32_t kScratchSize = 0x4000;
	inline constexpr uint32_t kMaxChainDepth = 6;

	struct View
	{
		const uint8_t* ram; // host pointer to guest physical 0
		const uint8_t* scratch; // host pointer to the scratchpad
		uint32_t ram_size; // bytes of RAM the guest can see
	};

	// Guest virtual address -> guest physical RAM offset. Covers main RAM through its KUSEG,
	// KSEG0 and KSEG1 mirrors. False for anything else, and for the kernel's first megabyte.
	[[nodiscard]] inline bool physical(const View& v, uint32_t va, uint32_t len, uint32_t& pa) noexcept
	{
		const uint32_t seg = va >> 28;
		if (seg != 0x0 && seg != 0x2 && seg != 0x3 && seg != 0x8 && seg != 0xA)
			return false;
		pa = va & 0x0FFF'FFFF;
		return pa >= kUserBase && pa < v.ram_size && len <= v.ram_size - pa;
	}

	// Guest virtual address -> host pointer, or nullptr.
	[[nodiscard]] inline const uint8_t* translate(const View& v, uint32_t va, uint32_t len) noexcept
	{
		if (va - kScratchBase < kScratchSize)
			return len <= kScratchSize - (va - kScratchBase) ? v.scratch + (va - kScratchBase) : nullptr;
		uint32_t pa;
		return physical(v, va, len, pa) ? v.ram + pa : nullptr;
	}

	template <class T>
		requires std::is_trivially_copyable_v<T>
	[[nodiscard]] inline bool read(const View& v, uint32_t va, T& out) noexcept
	{
		const uint8_t* p = translate(v, va, sizeof(T));
		if (!p)
			return false;
		std::memcpy(&out, p, sizeof(T)); // safe at any alignment; guest and host are both little-endian
		return true;
	}

	struct Chain
	{
		uint32_t base; // static address in the executable's data or bss
		uint8_t depth; // dereferences, at most kMaxChainDepth
		int32_t off[kMaxChainDepth]; // added after each dereference
	};

	// Walks the chain and returns the final address. Fails on a null, misaligned or
	// out-of-range pointer at any hop.
	[[nodiscard]] inline bool resolve(const View& v, const Chain& c, uint32_t& out) noexcept
	{
		uint32_t addr = c.base;
		for (uint8_t i = 0; i < c.depth; ++i)
		{
			uint32_t p;
			if (!read(v, addr, p))
				return false;
			if (p == 0 || (p & 3u) != 0)
				return false;
			addr = p + static_cast<uint32_t>(c.off[i]);
		}
		out = addr;
		return true;
	}
} // namespace ee
