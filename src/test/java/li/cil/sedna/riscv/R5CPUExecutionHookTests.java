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
        private long firstPhysicalAddress = Long.MIN_VALUE;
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
            if (writes == 0) firstPhysicalAddress = physicalAddress;
            lastPhysicalAddress = physicalAddress;
            lastSize = size;
            writes++;
        }
    }

    private static final class InterpreterTimingCpu extends R5CPUWithNativeExecution {
        private int interpreterFallbackSamples;
        private long interpreterFallbackNanos;

        private InterpreterTimingCpu(final li.cil.sedna.api.memory.MemoryMap memoryMap) {
            super(memoryMap, null);
        }

        @Override
        protected boolean tryStepNative() {
            return false;
        }

        @Override
        protected boolean shouldMeasureInterpreterFallback() {
            return true;
        }

        @Override
        protected void onInterpreterFallbackCompleted(final long elapsedNanos) {
            interpreterFallbackSamples++;
            interpreterFallbackNanos += elapsedNanos;
        }
    }

    private static final class SingleStepFallbackCpu extends R5CPUWithNativeExecution {
        private int nativeCalls;

        private SingleStepFallbackCpu(final li.cil.sedna.api.memory.MemoryMap memoryMap) {
            super(memoryMap, null);
        }

        @Override
        protected boolean tryStepNative() {
            nativeCalls++;
            if (nativeCalls == 1) return false;
            pc += 4;
            mcycle++;
            minstret++;
            return true;
        }

        @Override
        protected boolean shouldInterpretSingleStepAfterNativeFallback() {
            return true;
        }
    }

    @Test
    public void nativeFallbackInterpretsOneInstructionThenRetriesAlternateEngine() throws Exception {
        try (li.cil.sedna.api.device.PhysicalMemory ram =
                     li.cil.sedna.device.memory.Memory.create(RAM_SIZE)) {
            final li.cil.sedna.memory.SimpleMemoryMap memoryMap = new li.cil.sedna.memory.SimpleMemoryMap();
            memoryMap.addDevice(RAM_START, ram);
            memoryMap.store(RAM_START, 0x00108093L, li.cil.sedna.api.Sizes.SIZE_32_LOG2); // addi x1,x1,1
            memoryMap.store(RAM_START + 4, 0x0000006fL, li.cil.sedna.api.Sizes.SIZE_32_LOG2); // jal x0,0
            final SingleStepFallbackCpu cpu = new SingleStepFallbackCpu(memoryMap);
            cpu.reset(true, RAM_START);
            cpu.setXLEN(R5.XLEN_64);

            cpu.step(2);

            assertEquals(2, cpu.nativeCalls,
                    "the alternate engine must be retried immediately after one interpreted boundary instruction");
            assertEquals(1L, cpu.getDebugInterface().getGeneralRegisters()[1]);
            assertEquals(RAM_START + 8, cpu.getDebugInterface().getProgramCounter());
            assertEquals(2L, cpu.getInstructionsRetired());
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
        try (ram) {
        final li.cil.sedna.memory.SimpleMemoryMap memoryMap = new li.cil.sedna.memory.SimpleMemoryMap();
        memoryMap.addDevice(RAM_START, ram);
        final StoreHookCpu cpu = new StoreHookCpu(memoryMap);
        cpu.reset(true, RAM_START);
        cpu.setXLEN(R5.XLEN_64);
        memoryMap.store(RAM_START, R5Assembler.sd(1, 2, 0), li.cil.sedna.api.Sizes.SIZE_32_LOG2);
        memoryMap.store(RAM_START + 4, R5Assembler.sd(1, 2, 8), li.cil.sedna.api.Sizes.SIZE_32_LOG2);

        final long[] registers = cpu.getDebugInterface().getGeneralRegisters();
        final long expectedValue = 0x123456789ABCDEFL;
        final long expectedAddress = RAM_START + 0x800;
        registers[1] = expectedValue;
        registers[2] = expectedAddress;

        cpu.step(2);

        assertEquals(2, cpu.writes, "each successful store must emit one write notification");
        assertEquals(expectedAddress, cpu.firstPhysicalAddress,
                "the first TLB-miss notification must use the guest-physical address");
        assertEquals(expectedAddress + 8, cpu.lastPhysicalAddress,
                "the cached direct/device TLB notification must retain the guest-physical delta");
        assertEquals(Long.BYTES, cpu.lastSize, "the notification must report bytes, not sizeLog2");
        assertEquals(expectedValue, memoryMap.load(expectedAddress, li.cil.sedna.api.Sizes.SIZE_64_LOG2));
        assertEquals(expectedValue, memoryMap.load(expectedAddress + 8, li.cil.sedna.api.Sizes.SIZE_64_LOG2));
        }
    }

    @Test
    public void interpreterStoreReportsTranslatedPhysicalRange() throws Exception {
        try (li.cil.sedna.api.device.PhysicalMemory ram =
                     li.cil.sedna.device.memory.Memory.create(RAM_SIZE)) {
            final li.cil.sedna.memory.SimpleMemoryMap memoryMap = new li.cil.sedna.memory.SimpleMemoryMap();
            memoryMap.addDevice(RAM_START, ram);
            final StoreHookCpu cpu = new StoreHookCpu(memoryMap);
            cpu.reset(true, RAM_START);
            cpu.setXLEN(R5.XLEN_64);

            final long rootTable = RAM_START + 0x1000;
            final long level1Table = RAM_START + 0x2000;
            final long level0Table = RAM_START + 0x3000;
            final long codePhysical = RAM_START + 0x4000;
            final long dataPhysical = RAM_START + 0x8000;
            final long codeVirtual = 0x40000000L;
            final long dataVirtual = codeVirtual + 0x1000;

            memoryMap.store(rootTable + 8, Vm.pointerPTE(level1Table), li.cil.sedna.api.Sizes.SIZE_64_LOG2);
            memoryMap.store(level1Table, Vm.pointerPTE(level0Table), li.cil.sedna.api.Sizes.SIZE_64_LOG2);
            memoryMap.store(level0Table, Vm.leafPTE(codePhysical, Vm.PTE_CODE),
                    li.cil.sedna.api.Sizes.SIZE_64_LOG2);
            memoryMap.store(level0Table + 8, Vm.leafPTE(dataPhysical, Vm.PTE_DATA),
                    li.cil.sedna.api.Sizes.SIZE_64_LOG2);

            memoryMap.store(RAM_START, R5Assembler.csrrw(0, R5CSR.SATP, 3),
                    li.cil.sedna.api.Sizes.SIZE_32_LOG2);
            memoryMap.store(RAM_START + 4, R5Assembler.csrrw(0, R5CSR.MSTATUS, 5),
                    li.cil.sedna.api.Sizes.SIZE_32_LOG2);
            memoryMap.store(RAM_START + 8, R5Assembler.csrrw(0, R5CSR.MEPC, 4),
                    li.cil.sedna.api.Sizes.SIZE_32_LOG2);
            memoryMap.store(RAM_START + 12, R5Assembler.MRET,
                    li.cil.sedna.api.Sizes.SIZE_32_LOG2);
            memoryMap.store(codePhysical, R5Assembler.sd(1, 2, 0),
                    li.cil.sedna.api.Sizes.SIZE_32_LOG2);
            memoryMap.store(codePhysical + 4, R5Assembler.sd(1, 2, 8),
                    li.cil.sedna.api.Sizes.SIZE_32_LOG2);

            final long expectedValue = 0x1020304050607080L;
            final long[] registers = cpu.getDebugInterface().getGeneralRegisters();
            registers[1] = expectedValue;
            registers[2] = dataVirtual;
            registers[3] = R5.SATP_MODE_SV39 | (rootTable >>> R5.PAGE_ADDRESS_SHIFT);
            registers[4] = codeVirtual;
            registers[5] = (long) R5.PRIVILEGE_S << R5.STATUS_MPP_SHIFT;

            cpu.step(4);
            cpu.step(2);

            assertEquals(2, cpu.writes);
            assertEquals(dataPhysical, cpu.firstPhysicalAddress,
                    "SV39 TLB-miss STORE notification must report translated physical address");
            assertEquals(dataPhysical + 8, cpu.lastPhysicalAddress,
                    "SV39 TLB-hit STORE notification must retain translated physical address");
            assertEquals(Long.BYTES, cpu.lastSize);
            assertEquals(expectedValue,
                    memoryMap.load(dataPhysical, li.cil.sedna.api.Sizes.SIZE_64_LOG2));
            assertEquals(expectedValue,
                    memoryMap.load(dataPhysical + 8, li.cil.sedna.api.Sizes.SIZE_64_LOG2));
        }
    }

    @Test
    public void interpreterFallbackTimingHookMeasuresOnlyTheAlternateEngineFallbackPath() throws Exception {
        try (li.cil.sedna.api.device.PhysicalMemory ram =
                     li.cil.sedna.device.memory.Memory.create(RAM_SIZE)) {
            final li.cil.sedna.memory.SimpleMemoryMap memoryMap = new li.cil.sedna.memory.SimpleMemoryMap();
            memoryMap.addDevice(RAM_START, ram);
            memoryMap.store(RAM_START, 0x00100093L, li.cil.sedna.api.Sizes.SIZE_32_LOG2); // addi x1,x0,1
            final InterpreterTimingCpu cpu = new InterpreterTimingCpu(memoryMap);
            cpu.reset(true, RAM_START);
            cpu.setXLEN(R5.XLEN_64);

            cpu.step(1);

            assertEquals(1L, cpu.getDebugInterface().getGeneralRegisters()[1]);
            assertEquals(1, cpu.interpreterFallbackSamples,
                    "one failed alternate-engine attempt must produce one interpreter timing sample");
            assertTrue(cpu.interpreterFallbackNanos >= 0L,
                    "interpreter fallback elapsed time must be non-negative");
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
