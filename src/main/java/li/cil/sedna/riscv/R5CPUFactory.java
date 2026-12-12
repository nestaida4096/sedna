package li.cil.sedna.riscv;

import li.cil.sedna.api.memory.MemoryMap;

/**
 * Creates the CPU used by an {@link R5Board}.
 *
 * <p>The supplied memory map is the board's live physical memory map. The factory is called
 * while the board is being constructed, before guest RAM or other user devices are added.
 * Implementations must therefore retain the map and resolve devices as they are added rather
 * than assuming that RAM is already present.</p>
 */
@FunctionalInterface
public interface R5CPUFactory {
    R5CPU create(MemoryMap physicalMemory);
}
