package li.cil.sedna.riscv;

import li.cil.sedna.api.memory.MemoryMap;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

public final class R5BoardCpuFactoryTests {
    @Test
    public void customCpuFactoryReceivesTheBoardsLiveMemoryMap() {
        final AtomicReference<MemoryMap> receivedMemoryMap = new AtomicReference<>();
        final AtomicReference<R5CPU> createdCpu = new AtomicReference<>();

        final R5Board board = new R5Board(memoryMap -> {
            receivedMemoryMap.set(memoryMap);
            final R5CPU cpu = R5CPU.create(memoryMap);
            createdCpu.set(cpu);
            return cpu;
        });

        assertSame(board.getMemoryMap(), receivedMemoryMap.get());
        assertSame(createdCpu.get(), board.getCpu());
    }

    @Test
    public void defaultConstructorStillCreatesTheSednaCpu() {
        final R5Board board = new R5Board();

        assertNotNull(board.getCpu());
        assertNotNull(board.getMemoryMap());
    }

    @Test
    public void nullFactoryIsRejected() {
        assertThrows(NullPointerException.class, () -> new R5Board(null));
    }

    @Test
    public void factoryReturningNullIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new R5Board(memoryMap -> null));
    }
}
