package li.cil.sedna.riscv.device;

import li.cil.ceres.api.Serialized;
import li.cil.sedna.api.Interrupt;
import li.cil.sedna.api.Sizes;
import li.cil.sedna.api.device.InterruptController;
import li.cil.sedna.api.device.InterruptSource;
import li.cil.sedna.api.device.MemoryMappedDevice;
import li.cil.sedna.riscv.R5;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * PLIC with 31 interrupt sources and one M/S context pair per hart.
 * Contexts are laid out in hart order: machine then supervisor.
 */
@Serialized
public class R5PlatformLevelInterruptController implements MemoryMappedDevice, InterruptController, InterruptSource {
    public static final int INTERRUPT_COUNT = 31;

    private static final int PLIC_PRIORITY_BASE = 0x000004;
    private static final int PLIC_PENDING_BASE = 0x001000;
    private static final int PLIC_ENABLE_BASE = 0x002000;
    private static final int PLIC_ENABLE_STRIDE = 0x80;
    private static final int PLIC_CONTEXT_BASE = 0x200000;
    private static final int PLIC_CONTEXT_STRIDE = 0x1000;
    private static final int PLIC_LENGTH = 0x04000000;

    private static final int PLIC_SOURCE_COUNT = INTERRUPT_COUNT + 1;
    private static final int PLIC_SOURCE_MASK = INTERRUPT_COUNT;
    private static final int PLIC_CONTEXTS_PER_HART = 2;
    private static final int PLIC_MAX_PRIORITY = 7;

    private final int hartCount;
    private final int contextCount;
    private final int sourceWords;
    private final transient Interrupt[] interruptByContext;
    private final transient InterruptController[] hartControllers;
    private final int[] priorityBySource;
    private final int[] thresholdByContext;
    private final AtomicInteger[] pending;
    private final AtomicInteger[] claimed;
    private final int[] enabled;

    public R5PlatformLevelInterruptController() {
        this(1);
    }

    public R5PlatformLevelInterruptController(final int hartCount) {
        if (hartCount < 1 || hartCount > 64) {
            throw new IllegalArgumentException("PLIC hart count must be between 1 and 64.");
        }
        this.hartCount = hartCount;
        contextCount = Math.multiplyExact(hartCount, PLIC_CONTEXTS_PER_HART);
        sourceWords = (PLIC_SOURCE_COUNT + INTERRUPT_COUNT) >>> 5;
        interruptByContext = new Interrupt[contextCount];
        hartControllers = new InterruptController[hartCount];
        for (int hart = 0; hart < hartCount; hart++) {
            interruptByContext[contextIndex(hart, 0)] = new Interrupt(R5.MEIP_SHIFT);
            interruptByContext[contextIndex(hart, 1)] = new Interrupt(R5.SEIP_SHIFT);
        }

        priorityBySource = new int[PLIC_SOURCE_COUNT];
        thresholdByContext = new int[contextCount];
        pending = new AtomicInteger[sourceWords];
        claimed = new AtomicInteger[sourceWords];
        for (int i = 0; i < sourceWords; i++) {
            pending[i] = new AtomicInteger(0);
            claimed[i] = new AtomicInteger(0);
        }
        enabled = new int[Math.multiplyExact(sourceWords, contextCount)];
    }

    private static int contextIndex(final int hartId, final int privilegeContext) {
        return hartId * PLIC_CONTEXTS_PER_HART + privilegeContext;
    }

    /** Backwards-compatible hart-zero wiring. */
    public void setHart(final InterruptController interruptController) {
        setHart(0, interruptController);
    }

    public void setHart(final int hartId, final InterruptController interruptController) {
        if (hartId < 0 || hartId >= hartCount) {
            throw new IllegalArgumentException("PLIC hart ID is outside the configured range.");
        }
        if (interruptController == null) {
            throw new NullPointerException("interruptController");
        }
        hartControllers[hartId] = interruptController;
        for (int privilegeContext = 0; privilegeContext < PLIC_CONTEXTS_PER_HART; privilegeContext++) {
            interruptByContext[contextIndex(hartId, privilegeContext)].controller = interruptController;
        }
        updateInterrupts();
    }

    public int getHartCount() {
        return hartCount;
    }

    public InterruptController getHartInterruptController(final int hartId) {
        if (hartId < 0 || hartId >= hartCount) {
            throw new IllegalArgumentException("PLIC hart ID is outside the configured range.");
        }
        return hartControllers[hartId];
    }

    @Override
    public int getLength() {
        return PLIC_LENGTH;
    }

    @Override
    public int getSupportedSizes() {
        return 1 << Sizes.SIZE_32_LOG2;
    }

    public long load(final int offset, final int sizeLog2) {
        if (sizeLog2 != Sizes.SIZE_32_LOG2) {
            return 0;
        }

        if (offset >= PLIC_PRIORITY_BASE && offset < PLIC_PRIORITY_BASE + (PLIC_SOURCE_COUNT << 2)) {
            final int source = ((offset - PLIC_PRIORITY_BASE) >> 2) + 1;
            return priorityBySource[source];
        } else if (offset >= PLIC_PENDING_BASE && offset < PLIC_PENDING_BASE + (sourceWords << 2)) {
            final int word = (offset - PLIC_PENDING_BASE) >> 2;
            return pending[word].get();
        } else if (offset >= PLIC_ENABLE_BASE
                && offset < PLIC_ENABLE_BASE + contextCount * PLIC_ENABLE_STRIDE) {
            final int context = (offset - PLIC_ENABLE_BASE) / PLIC_ENABLE_STRIDE;
            final int word = (offset & (PLIC_ENABLE_STRIDE - 1)) >>> 2;
            return word < sourceWords ? enabled[context * sourceWords + word] : 0;
        } else if (offset >= PLIC_CONTEXT_BASE
                && offset < PLIC_CONTEXT_BASE + contextCount * PLIC_CONTEXT_STRIDE) {
            final int context = (offset - PLIC_CONTEXT_BASE) / PLIC_CONTEXT_STRIDE;
            final int contextOffset = offset & (PLIC_CONTEXT_STRIDE - 1);
            if (contextOffset == 0) {
                return thresholdByContext[context];
            } else if (contextOffset == 4) {
                final int value = claim(context);
                updateInterrupts();
                return value;
            }
        }

        return 0;
    }

    @Override
    public void store(final int offset, final long value, final int sizeLog2) {
        if (sizeLog2 != Sizes.SIZE_32_LOG2) {
            return;
        }

        final int intValue = (int) value;
        if (offset >= PLIC_PRIORITY_BASE && offset < PLIC_PRIORITY_BASE + (PLIC_SOURCE_COUNT << 2)) {
            final int source = ((offset - PLIC_PRIORITY_BASE) >> 2) + 1;
            priorityBySource[source] = intValue & PLIC_MAX_PRIORITY;
            updateInterrupts();
        } else if (offset >= PLIC_ENABLE_BASE
                && offset < PLIC_ENABLE_BASE + contextCount * PLIC_ENABLE_STRIDE) {
            final int context = (offset - PLIC_ENABLE_BASE) / PLIC_ENABLE_STRIDE;
            final int word = (offset & (PLIC_ENABLE_STRIDE - 1)) >>> 2;
            if (word < sourceWords) {
                enabled[context * sourceWords + word] = intValue;
                updateInterrupts();
            }
        } else if (offset >= PLIC_CONTEXT_BASE
                && offset < PLIC_CONTEXT_BASE + contextCount * PLIC_CONTEXT_STRIDE) {
            final int context = (offset - PLIC_CONTEXT_BASE) / PLIC_CONTEXT_STRIDE;
            final int contextOffset = offset & (PLIC_CONTEXT_STRIDE - 1);
            if (contextOffset == 0) {
                if (Integer.compareUnsigned(intValue, PLIC_MAX_PRIORITY) <= 0) {
                    thresholdByContext[context] = intValue;
                    updateInterrupts();
                }
            } else if (contextOffset == 4 && Integer.compareUnsigned(intValue, PLIC_SOURCE_COUNT) < 0) {
                setClaimed(intValue, false);
                updateInterrupts();
            }
        }
    }

    @Override
    public void raiseInterrupts(final int mask) {
        for (int i = 0, remaining = mask; remaining != 0; i++, remaining >>>= 1) {
            if ((remaining & 1) != 0) {
                setPending(i, true);
            }
        }
        updateInterrupts();
    }

    @Override
    public void lowerInterrupts(final int mask) {
        for (int i = 0, remaining = mask; remaining != 0; i++, remaining >>>= 1) {
            if ((remaining & 1) != 0) {
                setPending(i, false);
            }
        }
        updateInterrupts();
    }

    @Override
    public int getRaisedInterrupts() {
        return pending[0].get();
    }

    @Override
    public Iterable<Interrupt> getInterrupts() {
        return Arrays.asList(interruptByContext);
    }

    private boolean hasPending(final int context) {
        for (int i = 0; i < sourceWords; i++) {
            final int unclaimed = (pending[i].get() & ~claimed[i].get()) & enabled[context * sourceWords + i];
            if (unclaimed == 0) {
                continue;
            }

            for (int j = 0; j < 32; j++) {
                final int source = (i * 32) + j;
                final int priority = priorityBySource[source];
                if ((unclaimed & (1 << j)) != 0 && priority > thresholdByContext[context]) {
                    return true;
                }
            }
        }
        return false;
    }

    private void setPending(final int source, final boolean value) {
        final int word = source >>> 5;
        final int mask = 1 << (source & PLIC_SOURCE_MASK);
        if (value) {
            pending[word].updateAndGet(operand -> operand | mask);
        } else {
            pending[word].updateAndGet(operand -> operand & ~mask);
        }
    }

    private int claim(final int context) {
        int maxSource = 0;
        int maxPriority = thresholdByContext[context];
        for (int i = 0; i < sourceWords; i++) {
            final int unclaimed = (pending[i].get() & ~claimed[i].get()) & enabled[context * sourceWords + i];
            if (unclaimed == 0) {
                continue;
            }

            for (int j = 0; j < 32; j++) {
                final int source = (i * 32) + j;
                final int priority = priorityBySource[source];
                if ((unclaimed & (1 << j)) != 0 && priority > maxPriority) {
                    maxSource = source;
                    maxPriority = priority;
                }
            }
        }

        if (maxSource > 0) {
            setPending(maxSource, false);
            setClaimed(maxSource, true);
        }
        return maxSource;
    }

    private void setClaimed(final int source, final boolean value) {
        final int word = source >>> 5;
        final int mask = 1 << (source & PLIC_SOURCE_MASK);
        if (value) {
            claimed[word].updateAndGet(operand -> operand | mask);
        } else {
            claimed[word].updateAndGet(operand -> operand & ~mask);
        }
    }

    private void updateInterrupts() {
        for (int context = 0; context < contextCount; context++) {
            final Interrupt interrupt = interruptByContext[context];
            if (interrupt == null) {
                continue;
            }
            if (hasPending(context)) {
                interrupt.raiseInterrupt();
            } else {
                interrupt.lowerInterrupt();
            }
        }
    }
}
