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
}
