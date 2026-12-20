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
        final MappedMemoryRange range = board.getMemoryMap().getMemoryRange(PLIC_BASE).orElseThrow();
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
        final MappedMemoryRange range = board.getMemoryMap().getMemoryRange(0x02000000L).orElseThrow();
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
            final byte[] bytes = new byte[8192];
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
            final long sharedWord = RAM_BASE + 0x100;

            // LR.W x3, (x1); SW x2, 0(x1); SC.W x4, x2, (x1).
            board.getMemoryMap().store(RAM_BASE, 0x1000A1AF, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(RAM_BASE + 4, 0x0020A023, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(RAM_BASE + 8, 0x1820A22F, Sizes.SIZE_32_LOG2);
            board.getMemoryMap().store(sharedWord, 7, Sizes.SIZE_32_LOG2);

            hart1.getDebugInterface().getGeneralRegisters()[1] = sharedWord;
            hart1.getDebugInterface().getGeneralRegisters()[2] = 99;
            hart1.getDebugInterface().setProgramCounter(RAM_BASE);
            hart1.step(1);
            assertEquals(7, hart1.getDebugInterface().getGeneralRegisters()[3]);

            hart0.getDebugInterface().getGeneralRegisters()[1] = sharedWord;
            hart0.getDebugInterface().getGeneralRegisters()[2] = 42;
            hart0.getDebugInterface().setProgramCounter(RAM_BASE + 4);
            hart0.step(1);

            hart1.getDebugInterface().setProgramCounter(RAM_BASE + 8);
            hart1.step(1);
            assertEquals(1, hart1.getDebugInterface().getGeneralRegisters()[4],
                    "SC must fail after a conflicting store by another hart");
            assertEquals(42, board.getMemoryMap().load(sharedWord, Sizes.SIZE_32_LOG2));
        } finally {
            board.removeDevice(ram);
            ram.close();
        }
    }
}
