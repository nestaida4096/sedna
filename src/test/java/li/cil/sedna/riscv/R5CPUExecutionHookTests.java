package li.cil.sedna.riscv;

import li.cil.sedna.memory.SimpleMemoryMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public final class R5CPUExecutionHookTests {
    private static final class HookCpu extends R5CPUWithNativeExecution {
        private boolean invoked;

        private HookCpu() {
            super(new SimpleMemoryMap(), null);
        }

        @Override
        protected boolean tryStepNative() {
            invoked = true;
            pc += 4;
            mcycle++;
            minstret++;
            return true;
        }
    }

    @Test
    public void alternateEngineHookRunsAtInstructionBoundary() {
        final HookCpu cpu = new HookCpu();

        cpu.step(1);

        assertTrue(cpu.invoked);
        assertEquals(1, cpu.getTime());
        assertEquals(1, cpu.getInstructionsRetired());
        assertEquals(0x1004, cpu.getDebugInterface().getProgramCounter());
    }
}
