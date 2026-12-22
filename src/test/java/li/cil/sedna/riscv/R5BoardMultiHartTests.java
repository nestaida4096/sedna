package li.cil.sedna.riscv;

import li.cil.sedna.api.Sizes;
import li.cil.sedna.api.device.PhysicalMemory;
import li.cil.sedna.api.memory.MappedMemoryRange;
import li.cil.sedna.device.memory.Memory;
import li.cil.sedna.riscv.device.R5PlatformLevelInterruptController;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public final class R5BoardMultiHartTests {
    private static final long RAM_BASE = 0x80000000L;
    private static final long PLIC_BASE = 0x0C000000L;

    @Test
    public void createsDistinctHartsWithStableArchitecturalIds() {
        final R5Board board = new R5Board(R5CPU::create, 4);

        assertEquals(4, board.getHartCount());
        final List<R5CPU> cpus = board.getCpus();
        assertEquals(4, cpus.size());
        for (int hartId = 0; hartId < cpus.size(); hartId++) {
            assertInstanceOf(R5CPUBase.class, cpus.get(hartId));
            assertEquals(hartId, ((R5CPUBase) cpus.get(hartId)).getHartId());
        }
        assertSame(board.getCpu(), cpus.get(0));
        assertThrows(UnsupportedOperationException.class, () -> cpus.add(cpus.get(0)));
    }

    @Test
    public void rejectsInvalidHartCounts() {
        assertThrows(IllegalArgumentException.class, () -> new R5Board(R5CPU::create, 0));
        assertThrows(IllegalArgumentException.class, () -> new R5Board(R5CPU::create, 65));
    }

    @Test
    public void routesPlicMachineInterruptToOnlyEnabledHartContext() throws Exception {
        final R5Board board = new R5Board(R5CPU::create, 2);
        final MappedMemoryRange range = board.getMemoryMap().getMemoryRange(PLIC_BASE);
        final R5PlatformLevelInterruptController plic =
                (R5PlatformLevelInterruptController) range.device;

        plic.store(0x000004, 1, Sizes.SIZE_32_LOG2); // Source 1 priority.
        plic.store(0x002000 + 2 * 0x80, 1 << 1, Sizes.SIZE_32_LOG2); // Hart 1 machine enable.
        plic.raiseInterrupts(1 << 1);

        final List<R5CPU> cpus = board.getCpus();
        assertEquals(0, cpus.get(0).getRaisedInterrupts() & R5.MEIP_MASK);
        assertNotEquals(0, cpus.get(1).getRaisedInterrupts() & R5.MEIP_MASK);
        assertEquals(1, plic.load(0x200000 + 2 * 0x1000 + 4, Sizes.SIZE_32_LOG2));
        assertEquals(0, cpus.get(1).getRaisedInterrupts() & R5.MEIP_MASK);
    }

    @Test
    public void routesClintSoftwareInterruptToSelectedHart() throws Exception {
        final R5Board board = new R5Board(R5CPU::create, 2);
        final MappedMemoryRange range = board.getMemoryMap().getMemoryRange(0x02000000L);
        final li.cil.sedna.riscv.device.R5CoreLocalInterrupter clint =
                (li.cil.sedna.riscv.device.R5CoreLocalInterrupter) range.device;

        clint.store(4, 1, Sizes.SIZE_32_LOG2); // MSIP for hart 1.
        assertEquals(0, board.getCpus().get(0).getRaisedInterrupts() & R5.MSIP_MASK);
        assertNotEquals(0, board.getCpus().get(1).getRaisedInterrupts() & R5.MSIP_MASK);
    }

    @Test
    public void deviceTreePublishesAllHartsAndPlicRoutes() throws Exception {
        final R5Board board = new R5Board(R5CPU::create, 2);
        final PhysicalMemory ram = Memory.create(1024 * 1024);
        assertTrue(board.addDevice(RAM_BASE, ram));
        try {
            board.initialize(RAM_BASE);
            final long dtbAddress = board.getMemoryMap().load(0x1010, Sizes.SIZE_64_LOG2);
            final byte[] header = new byte[8];
            for (int i = 0; i < header.length; i++) {
                header[i] = (byte) board.getMemoryMap().load(dtbAddress + i, Sizes.SIZE_8_LOG2);
            }
            final int totalSize = java.nio.ByteBuffer.wrap(header)
                    .order(java.nio.ByteOrder.BIG_ENDIAN).getInt(4);
            assertTrue(totalSize >= 40 && totalSize <= 64 * 1024,
                    "invalid FDT total size: " + totalSize);
            final byte[] bytes = new byte[totalSize];
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) board.getMemoryMap().load(dtbAddress + i, Sizes.SIZE_8_LOG2);
            }
            final String dtb = new String(bytes, StandardCharsets.ISO_8859_1);
            assertTrue(dtb.contains("cpu@0"));
            assertTrue(dtb.contains("cpu@1"));
            assertTrue(dtb.contains("interrupts-extended"));
        } finally {
            board.removeDevice(ram);
            ram.close();
        }
    }

    @Test
    public void storeByOneHartInvalidatesAnotherHartsReservation() throws Exception {
        final R5Board board = new R5Board(R5CPU::create, 2);
        final PhysicalMemory ram = Memory.create(1024 * 1024);
        assertTrue(board.addDevice(RAM_BASE, ram));
        try {
            board.initialize(RAM_BASE);
            final R5CPUBase hart0 = (R5CPUBase) board.getCpus().get(0);
            final R5CPUBase hart1 = (R5CPUBase) board.getCpus().get(1);
            resetHarts(board, RAM_BASE);
            final long sharedWord = RAM_BASE + 0x100;

            // LR.W x3, (x1); SW x2, 0(x1); SC.W x4, x2, (x1).
            board.getMemoryMap().store(RAM_BASE, 0x1000A1AF, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(RAM_BASE + 4, 0x0020A023, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(RAM_BASE + 8, 0x1820A22F, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(sharedWord, 7, Sizes.SIZE_32_LOG2);

            hart1.getDebugInterface().getGeneralRegisters()[1] = sharedWord;
            hart1.getDebugInterface().getGeneralRegisters()[2] = 99;
            hart1.getDebugInterface().setProgramCounter(RAM_BASE);
            hart1.getDebugInterface().step();
            assertEquals(7, hart1.getDebugInterface().getGeneralRegisters()[3]);

            hart0.getDebugInterface().getGeneralRegisters()[1] = sharedWord;
            hart0.getDebugInterface().getGeneralRegisters()[2] = 42;
            hart0.getDebugInterface().setProgramCounter(RAM_BASE + 4);
            hart0.getDebugInterface().step();

            hart1.getDebugInterface().setProgramCounter(RAM_BASE + 8);
            hart1.getDebugInterface().step();
            assertEquals(1, hart1.getDebugInterface().getGeneralRegisters()[4],
                    "SC must fail after a conflicting store by another hart");
            assertEquals(42, board.getMemoryMap().load(sharedWord, Sizes.SIZE_32_LOG2));
        } finally {
            board.removeDevice(ram);
            ram.close();
        }
    }

    @Test
    public void routesPlicSupervisorInterruptToSelectedHart() throws Exception {
        final R5Board board = new R5Board(R5CPU::create, 2);
        final R5PlatformLevelInterruptController plic =
                (R5PlatformLevelInterruptController) board.getMemoryMap()
                        .getMemoryRange(PLIC_BASE).device;

        plic.store(0x000004, 3, Sizes.SIZE_32_LOG2);
        plic.store(0x002000 + 3 * 0x80, 1 << 1, Sizes.SIZE_32_LOG2); // Hart 1 supervisor enable.
        plic.raiseInterrupts(1 << 1);

        final int supervisorExternalMask = 1 << R5.SEIP_SHIFT;
        assertEquals(0, board.getCpus().get(0).getRaisedInterrupts() & supervisorExternalMask);
        assertNotEquals(0, board.getCpus().get(1).getRaisedInterrupts() & supervisorExternalMask);
        assertEquals(1, plic.load(0x200000 + 3 * 0x1000 + 4, Sizes.SIZE_32_LOG2));
        assertEquals(0, board.getCpus().get(1).getRaisedInterrupts() & supervisorExternalMask);
        plic.store(0x200000 + 3 * 0x1000 + 4, 1, Sizes.SIZE_32_LOG2); // Complete source 1.
        assertEquals(0, board.getCpus().get(1).getRaisedInterrupts() & supervisorExternalMask);
    }

    @Test
    public void routesClintTimerInterruptToSelectedHart() throws Exception {
        final R5Board board = new R5Board(R5CPU::create, 2);
        final li.cil.sedna.riscv.device.R5CoreLocalInterrupter clint =
                (li.cil.sedna.riscv.device.R5CoreLocalInterrupter) board.getMemoryMap()
                        .getMemoryRange(0x02000000L).device;

        clint.store(0x4008, 0, Sizes.SIZE_64_LOG2); // mtimecmp for hart 1.
        clint.step(1); // Equal mtime/mtimecmp is due.
        final int timerMask = 1 << R5.MTIP_SHIFT;
        assertEquals(0, board.getCpus().get(0).getRaisedInterrupts() & timerMask);
        assertNotEquals(0, board.getCpus().get(1).getRaisedInterrupts() & timerMask);
    }

    @Test
    public void sharedRamWritesAndAmoAreVisibleAcrossHarts() throws Exception {
        final R5Board board = new R5Board(R5CPU::create, 2);
        final PhysicalMemory ram = Memory.create(1024 * 1024);
        assertTrue(board.addDevice(RAM_BASE, ram));
        try {
            final long sharedWord = RAM_BASE + 0x100;
            final long[] instructions = {
                    0x0020A023L, // sw x2, 0(x1)
                    0x0020A1AFL, // amoadd.w x3, x2, (x1)
                    0x0000A203L  // lw x4, 0(x1)
            };
            for (int i = 0; i < instructions.length; i++) {
                board.getMemoryMap().store(RAM_BASE + i * 4L, instructions[i], Sizes.SIZE_32_LOG2);
            }
            board.getMemoryMap().store(sharedWord, 0, Sizes.SIZE_32_LOG2);

            final R5CPUBase hart0 = (R5CPUBase) board.getCpus().get(0);
            final R5CPUBase hart1 = (R5CPUBase) board.getCpus().get(1);
            resetHarts(board, RAM_BASE);
            hart0.getDebugInterface().getGeneralRegisters()[1] = sharedWord;
            hart0.getDebugInterface().getGeneralRegisters()[2] = 42;
            hart0.getDebugInterface().setProgramCounter(RAM_BASE);
            hart0.getDebugInterface().step();
            assertEquals(42, board.getMemoryMap().load(sharedWord, Sizes.SIZE_32_LOG2));

            hart1.getDebugInterface().getGeneralRegisters()[1] = sharedWord;
            hart1.getDebugInterface().getGeneralRegisters()[2] = 5;
            hart1.getDebugInterface().setProgramCounter(RAM_BASE + 4);
            hart1.getDebugInterface().step();
            assertEquals(42, hart1.getDebugInterface().getGeneralRegisters()[3]);
            assertEquals(47, board.getMemoryMap().load(sharedWord, Sizes.SIZE_32_LOG2));

            hart0.getDebugInterface().setProgramCounter(RAM_BASE + 8);
            hart0.getDebugInterface().step();
            assertEquals(47, hart0.getDebugInterface().getGeneralRegisters()[4]);
        } finally {
            board.removeDevice(ram);
            ram.close();
        }
    }

    @Test
    public void unrelatedHartStoreDoesNotInvalidateReservation() throws Exception {
        final R5Board board = new R5Board(R5CPU::create, 2);
        final PhysicalMemory ram = Memory.create(1024 * 1024);
        assertTrue(board.addDevice(RAM_BASE, ram));
        try {
            final long reservedWord = RAM_BASE + 0x100;
            final long unrelatedWord = RAM_BASE + 0x200;
            // LR.W x3, (x1); SW x2, 0(x1); SC.W x4, x2, (x1).
            board.getMemoryMap().store(RAM_BASE, 0x1000A1AF, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(RAM_BASE + 4, 0x0020A023, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(RAM_BASE + 8, 0x1820A22F, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(reservedWord, 7, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(unrelatedWord, 0, Sizes.SIZE_32_LOG2);

            final R5CPUBase reservingHart = (R5CPUBase) board.getCpus().get(1);
            resetHarts(board, RAM_BASE);
            reservingHart.getDebugInterface().getGeneralRegisters()[1] = reservedWord;
            reservingHart.getDebugInterface().getGeneralRegisters()[2] = 99;
            reservingHart.getDebugInterface().setProgramCounter(RAM_BASE);
            reservingHart.getDebugInterface().step();

            final R5CPUBase otherHart = (R5CPUBase) board.getCpus().get(0);
            otherHart.getDebugInterface().getGeneralRegisters()[1] = unrelatedWord;
            otherHart.getDebugInterface().getGeneralRegisters()[2] = 42;
            otherHart.getDebugInterface().setProgramCounter(RAM_BASE + 4);
            otherHart.getDebugInterface().step();

            reservingHart.getDebugInterface().setProgramCounter(RAM_BASE + 8);
            reservingHart.getDebugInterface().step();
            assertEquals(0, reservingHart.getDebugInterface().getGeneralRegisters()[4],
                    "an unrelated write must not invalidate this LR reservation");
            assertEquals(99, board.getMemoryMap().load(reservedWord, Sizes.SIZE_32_LOG2));
            assertEquals(42, board.getMemoryMap().load(unrelatedWord, Sizes.SIZE_32_LOG2));
        } finally {
            board.removeDevice(ram);
            ram.close();
        }
    }

    @Test
    public void guestSystemResetPreservesLifetimeRetiredCounter() throws Exception {
        final R5Board board = new R5Board(R5CPU::create);
        final PhysicalMemory ram = Memory.create(1024 * 1024);
        assertTrue(board.addDevice(RAM_BASE, ram));
        try {
            board.initialize(RAM_BASE);
            resetHarts(board, RAM_BASE);
            board.setRunning(true);

            // addi x3, x0, 1; sw x2, 0(x1) (SYSCON_RESET).
            board.getMemoryMap().store(RAM_BASE, 0x00100193, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(RAM_BASE + 4, 0x0020A023, Sizes.SIZE_32_LOG2);
            final R5CPU cpu = board.getCpu();
            cpu.getDebugInterface().getGeneralRegisters()[1] = 0x01000000L;
            cpu.getDebugInterface().getGeneralRegisters()[2] = 0x1000L;
            cpu.getDebugInterface().setProgramCounter(RAM_BASE);

            board.stepHarts(1);
            final long retiredBeforeReset = board.getTotalInstructionsRetired();
            assertTrue(retiredBeforeReset > 0L);
            assertEquals(0L, board.getGuestSystemResetCount());

            board.stepHarts(1);

            assertTrue(board.isRestarting(), "guest SYSCON_RESET must restart the board");
            assertEquals(1L, board.getGuestSystemResetCount());
            assertEquals(0L, cpu.getInstructionsRetired(),
                    "the architectural minstret CSR must still reset to zero");
            assertEquals(retiredBeforeReset, board.getTotalInstructionsRetired(),
                    "the board-level lifetime total must preserve work retired before reset");
        } finally {
            board.removeDevice(ram);
            ram.close();
        }
    }

    @Test
    public void resetRestoresEveryHart() {
        final R5Board board = new R5Board(R5CPU::create, 4);
        for (final R5CPU cpu : board.getCpus()) {
            cpu.getDebugInterface().getGeneralRegisters()[7] = 1234;
        }
        board.reset();
        for (final R5CPU cpu : board.getCpus()) {
            assertEquals(0, cpu.getDebugInterface().getGeneralRegisters()[7]);
        }
    }

    @Test
    public void guestSystemResetPreservesLifetimeRetiredCounter() throws Exception {
        final R5Board board = new R5Board(R5CPU::create);
        final PhysicalMemory ram = Memory.create(1024 * 1024);
        assertTrue(board.addDevice(RAM_BASE, ram));
        try {
            board.initialize(RAM_BASE);
            resetHarts(board, RAM_BASE);
            board.setRunning(true);

            // addi x3, x0, 1; sw x2, 0(x1) (SYSCON_RESET).
            board.getMemoryMap().store(RAM_BASE, 0x00100193, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(RAM_BASE + 4, 0x0020A023, Sizes.SIZE_32_LOG2);
            final R5CPU cpu = board.getCpu();
            cpu.getDebugInterface().getGeneralRegisters()[1] = 0x01000000L;
            cpu.getDebugInterface().getGeneralRegisters()[2] = 0x1000L;
            cpu.getDebugInterface().setProgramCounter(RAM_BASE);

            board.stepHarts(1);
            final long retiredBeforeReset = board.getTotalInstructionsRetired();
            assertTrue(retiredBeforeReset > 0L);
            assertEquals(0L, board.getGuestSystemResetCount());

            board.stepHarts(1);

            assertTrue(board.isRestarting(), "guest SYSCON_RESET must restart the board");
            assertEquals(1L, board.getGuestSystemResetCount());
            assertEquals(0L, cpu.getInstructionsRetired(),
                    "the architectural minstret CSR must still reset to zero");
            assertEquals(retiredBeforeReset, board.getTotalInstructionsRetired(),
                    "the board-level lifetime total must preserve work retired before reset");
        } finally {
            board.removeDevice(ram);
            ram.close();
        }
    }

    @Test
    public void distributesSmallRemainderBudgetsRoundRobin() throws Exception {
        final R5Board board = new R5Board(R5CPU::create, 4);
        final PhysicalMemory ram = Memory.create(1024 * 1024);
        assertTrue(board.addDevice(RAM_BASE, ram));
        try {
            // WFI: after entering the wait state, step(cycles) advances mcycle
            // without executing additional instructions or accumulating trace debt.
            board.getMemoryMap().store(RAM_BASE, 0x10500073, Sizes.SIZE_32_LOG2);
            resetHarts(board, RAM_BASE);
            for (final R5CPU cpu : board.getCpus()) {
                cpu.getDebugInterface().step();
            }
            final long[] before = board.getCpus().stream().mapToLong(R5CPU::getTime).toArray();
            board.setRunning(true);

            for (int i = 0; i < 4; i++) {
                board.stepHarts(1);
            }
            for (int hartId = 0; hartId < board.getHartCount(); hartId++) {
                assertEquals(before[hartId] + 1L, board.getCpus().get(hartId).getTime(),
                        "remainder cycles must rotate instead of always favoring hart zero");
            }
        } finally {
            board.removeDevice(ram);
            ram.close();
        }
    }

    private static void resetHarts(final R5Board board, final long programCounter) {
        for (final R5CPU cpu : board.getCpus()) {
            ((R5CPUBase) cpu).reset(true, programCounter);
            cpu.setXLEN(R5.XLEN_64);
        }
    }

}
