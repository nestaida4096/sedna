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

    /**
     * Creates a CPU for a specific hart. Existing single-hart factories remain source-compatible.
     * Sedna CPU implementations receive the architectural hart ID before the board is published.
     */
    default R5CPU create(final MemoryMap physicalMemory, final int hartId) {
        if (hartId < 0) {
            throw new IllegalArgumentException("Hart ID must not be negative.");
        }
        final R5CPU cpu = create(physicalMemory);
        if (cpu instanceof R5CPUBase base) {
            base.setHartId(hartId);
        }
        return cpu;
    }
}
