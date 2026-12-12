package li.cil.sedna.riscv;

import li.cil.sedna.api.device.rtc.RealTimeCounter;
import li.cil.sedna.api.memory.MemoryMap;

import javax.annotation.Nullable;

/**
 * Base class for CPU implementations that accelerate selected instruction sequences
 * while retaining Sedna's Java interpreter for instructions outside that subset.
 *
 * <p>{@link #tryStepNative()} is called at an architectural instruction boundary after
 * interrupt arbitration. Return {@code true} only if the alternate engine made progress
 * and updated the architectural PC, cycle counter and retired-instruction counter.
 * Return {@code false} to execute the current instruction through Sedna's interpreter.</p>
 */
public abstract class R5CPUWithNativeExecution extends R5CPUImpl {
    protected R5CPUWithNativeExecution(final MemoryMap physicalMemory, @Nullable final RealTimeCounter rtc) {
        super(physicalMemory, rtc);
    }

    @Override
    protected abstract boolean tryStepNative();
}
