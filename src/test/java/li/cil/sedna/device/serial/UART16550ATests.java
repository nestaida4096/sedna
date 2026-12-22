package li.cil.sedna.device.serial;

import li.cil.sedna.api.Sizes;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UART16550ATests {
    @Test
    void timedReadReturnsTransmittedByteAndNonNegativeLockTimings() {
        UART16550A uart = new UART16550A();
        uart.store(0, 'A', Sizes.SIZE_8_LOG2);

        UART16550A.TimedRead result = uart.readTimed();

        assertEquals('A', result.value());
        assertTrue(result.lockWaitNanos() >= 0L);
        assertTrue(result.readNanos() >= 0L);
        assertEquals(-1, uart.readTimed().value());
    }

    @Test
    void putBytesHonorsReceiveFifoCapacity() throws Exception {
        UART16550A uart = new UART16550A();
        uart.store(2, 1, Sizes.SIZE_8_LOG2); // Enable the 16-byte FIFO.
        byte[] input = new byte[17];
        for (int i = 0; i < input.length; i++) {
            input[i] = (byte) (i + 1);
        }

        assertEquals(16, uart.putBytes(input));
        for (int i = 0; i < 16; i++) {
            assertEquals(input[i], (byte) uart.load(0, Sizes.SIZE_8_LOG2));
        }
    }

    @Test
    void resetClearsUartStateAfterDeviceLockedInput() {
        UART16550A uart = new UART16550A();
        uart.store(2, 1, Sizes.SIZE_8_LOG2);
        assertEquals(1, uart.putBytes(new byte[]{42}));

        uart.reset();

        assertEquals(0, uart.load(0, Sizes.SIZE_8_LOG2));
        assertEquals(-1, uart.readTimed().value());
    }
}
