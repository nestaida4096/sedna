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


    private static final long RAM_START = 0x80000000L;
    private static final int RAM_SIZE = 64 * 1024;

    private static final class StoreHookCpu extends R5CPUWithNativeExecution {
        private long lastPhysicalAddress = Long.MIN_VALUE;
        private int lastSize = -1;
        private int writes;

        private StoreHookCpu(final li.cil.sedna.api.memory.MemoryMap memoryMap) {
            super(memoryMap, null);
        }

        @Override
        protected boolean tryStepNative() {
            return false;
        }

        @Override
        protected void onInterpreterMemoryWrite(final long physicalAddress, final int size) {
            lastPhysicalAddress = physicalAddress;
            lastSize = size;
            writes++;
        }
    }

    @Test
    public void interpreterStoreReportsPhysicalRangeForDirectAndHeapBackedRam() throws Exception {
        assertStoreRange(li.cil.sedna.device.memory.Memory.create(RAM_SIZE));
        assertStoreRange(new li.cil.sedna.device.memory.ByteBufferMemory(
                RAM_SIZE, java.nio.ByteBuffer.allocate(RAM_SIZE)));
    }

    private static void assertStoreRange(final li.cil.sedna.api.device.PhysicalMemory ram)
            throws Exception {
        final li.cil.sedna.memory.SimpleMemoryMap memoryMap = new li.cil.sedna.memory.SimpleMemoryMap();
        memoryMap.addDevice(RAM_START, ram);
        final StoreHookCpu cpu = new StoreHookCpu(memoryMap);
        cpu.reset(true, RAM_START);
        cpu.setXLEN(R5.XLEN_64);
        memoryMap.store(RAM_START, R5Assembler.sd(1, 2, 0), li.cil.sedna.api.Sizes.SIZE_32_LOG2);

        final long[] registers = cpu.getDebugInterface().getGeneralRegisters();
        final long expectedValue = 0x123456789ABCDEFL;
        final long expectedAddress = RAM_START + 0x800;
        registers[1] = expectedValue;
        registers[2] = expectedAddress;

        cpu.step(1);

        assertEquals(1, cpu.writes, "one successful store must emit one write notification");
        assertEquals(expectedAddress, cpu.lastPhysicalAddress,
                "the notification must use the guest-physical address");
        assertEquals(Long.BYTES, cpu.lastSize, "the notification must report bytes, not sizeLog2");
        assertEquals(expectedValue, memoryMap.load(expectedAddress, li.cil.sedna.api.Sizes.SIZE_64_LOG2));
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
