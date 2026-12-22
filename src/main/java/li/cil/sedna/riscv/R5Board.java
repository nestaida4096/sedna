package li.cil.sedna.riscv;

import li.cil.ceres.api.Serialized;
import li.cil.sedna.api.Board;
import li.cil.sedna.api.Sizes;
import li.cil.sedna.api.device.*;
import li.cil.sedna.api.device.rtc.RealTimeCounter;
import li.cil.sedna.api.devicetree.DeviceNames;
import li.cil.sedna.api.devicetree.DevicePropertyNames;
import li.cil.sedna.api.devicetree.DeviceTree;
import li.cil.sedna.api.memory.MappedMemoryRange;
import li.cil.sedna.api.memory.MemoryAccessException;
import li.cil.sedna.api.memory.MemoryMap;
import li.cil.sedna.api.memory.MemoryRangeAllocationStrategy;
import li.cil.sedna.device.flash.FlashMemoryDevice;
import li.cil.sedna.devicetree.DeviceTreeRegistry;
import li.cil.sedna.devicetree.FlattenedDeviceTree;
import li.cil.sedna.gdbstub.GDBStub;
import li.cil.sedna.memory.SimpleMemoryMap;
import li.cil.sedna.riscv.device.R5CoreLocalInterrupter;
import li.cil.sedna.riscv.device.R5PlatformLevelInterruptController;
import li.cil.sedna.riscv.device.R5SystemController;
import li.cil.sedna.riscv.devicetree.R5CoreLocalInterrupterProvider;
import li.cil.sedna.riscv.devicetree.R5PlatformLevelInterruptControllerProvider;
import li.cil.sedna.riscv.exception.R5SystemPowerOffException;
import li.cil.sedna.riscv.exception.R5SystemResetException;

import javax.annotation.Nullable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalLong;

public final class R5Board implements Board {
    // R5Board owns these platform devices, so their standard DTB descriptions must
    // be available even when the embedding application adds providers for custom devices.
    static {
        DeviceTreeRegistry.putProvider(R5CoreLocalInterrupter.class,
                new R5CoreLocalInterrupterProvider());
        DeviceTreeRegistry.putProvider(R5PlatformLevelInterruptController.class,
                new R5PlatformLevelInterruptControllerProvider());
    }
    private static final long SYSCON_ADDRESS = 0x01000000L;
    private static final long CLINT_ADDRESS = 0x02000000L;
    private static final long PLIC_ADDRESS = 0x0C000000L;

    private static final long FLASH_ADDRESS = 0x1000L; // R5CPU starts executing at 0x1000.
    private static final int FLASH_SIZE = 0x100; // Just needs to fit "jump to firmware".

    private final MemoryRangeAllocationStrategy allocationStrategy = new R5MemoryRangeAllocationStrategy();

    private final MemoryMap memoryMap;
    private final RealTimeCounter rtc;
    private final FlashMemoryDevice flash;
    private final List<MemoryMappedDevice> devices = new ArrayList<>();
    private final List<Steppable> steppableDevices = new ArrayList<>();
    private MemoryMappedDevice standardOutputDevice;
    private GDBStub gdbStub;

    @Serialized
    private final R5CPU cpu;
    @Serialized
    private final List<R5CPU> additionalCpus = new ArrayList<>();
    private transient volatile List<R5CPU> cpuView;
    private transient int nextHartRemainder;
    // Preserve VM-lifetime retired-instruction accounting across guest-triggered
    // system resets. The architectural per-hart minstret CSR is still reset normally.
    @Serialized
    private long[] retiredInstructionsBeforeReset = new long[1];
    @Serialized
    private long guestSystemResetCount;
    @Serialized
    private long guestSystemPowerOffCount;
    @Serialized
    private final R5CoreLocalInterrupter clint;
    @Serialized
    private final R5PlatformLevelInterruptController plic;
    @Serialized
    private String bootargs;
    @Serialized
    private boolean isRunning;
    @Serialized
    private boolean isRestarting;

    public R5Board() {
        this(R5CPU::create);
    }

    /**
     * Creates a board using the supplied CPU implementation.
     *
     * <p>The factory receives the board's live memory map before any guest memory or
     * user devices are added. The CPU is registered with the board scheduler and wired
     * to the CLINT and PLIC exactly like the default Sedna CPU.</p>
     */
    public R5Board(final R5CPUFactory cpuFactory) {
        this(cpuFactory, 1);
    }

    /**
     * Creates a time-sliced multi-hart board. Harts share physical memory and are
     * stepped sequentially, preserving instruction-boundary atomicity.
     * Native execution engines remain restricted to single-hart boards.
     */
    public R5Board(final R5CPUFactory cpuFactory, final int hartCount) {
        if (cpuFactory == null) {
            throw new NullPointerException("cpuFactory");
        }
        if (hartCount < 1 || hartCount > 64) {
            throw new IllegalArgumentException("Hart count must be between 1 and 64.");
        }

        memoryMap = new SimpleMemoryMap();
        final List<R5CPU> createdCpus = new ArrayList<>(hartCount);
        for (int hartId = 0; hartId < hartCount; hartId++) {
            final R5CPU createdCpu = cpuFactory.create(memoryMap, hartId);
            if (createdCpu == null) {
                throw new IllegalArgumentException("CPU factory returned null for hart " + hartId);
            }
            if (hartCount > 1 && (!(createdCpu instanceof R5CPUBase)
                    || createdCpu instanceof R5CPUWithNativeExecution)) {
                throw new IllegalArgumentException(
                        "Multi-hart boards require Sedna interpreter CPUs; native DBT is single-hart only.");
            }
            createdCpus.add(createdCpu);
        }

        retiredInstructionsBeforeReset = new long[hartCount];
        cpu = createdCpus.get(0);
        additionalCpus.addAll(createdCpus.subList(1, createdCpus.size()));
        for (R5CPU currentCpu : createdCpus) {
            if (currentCpu instanceof R5CPUBase base) {
                base.setSharedStoreObserver((address, size) ->
                        invalidateOtherHartReservations(currentCpu, address, size));
            }
        }
        rtc = cpu;

        flash = new FlashMemoryDevice(FLASH_SIZE);
        clint = new R5CoreLocalInterrupter(rtc);
        plic = new R5PlatformLevelInterruptController(hartCount);
        steppableDevices.addAll(createdCpus);

        for (int hartId = 0; hartId < createdCpus.size(); hartId++) {
            final R5CPU currentCpu = createdCpus.get(hartId);
            clint.putHart(hartId, currentCpu);
            plic.setHart(hartId, currentCpu);
        }

        addDevice(SYSCON_ADDRESS, new R5SystemController());
        addDevice(CLINT_ADDRESS, clint);
        addDevice(PLIC_ADDRESS, plic);
        addDevice(FLASH_ADDRESS, flash);
    }

    private void invalidateOtherHartReservations(
            final R5CPU writer, final long physicalAddress, final int size) {
        for (final R5CPU currentCpu : getCpus()) {
            if (currentCpu != writer) {
                if (currentCpu instanceof R5CPUBase base) {
                    base.invalidateReservation(physicalAddress, size);
                } else {
                    currentCpu.invalidateReservation();
                }
            }
        }
    }

    public boolean isRunning() {
        return isRunning && !isRestarting;
    }

    public void setRunning(final boolean value) {
        isRunning = value;
    }

    public boolean isRestarting() {
        return isRestarting;
    }

    public R5CPU getCpu() {
        return cpu;
    }

    /** Returns all guest harts in architectural hart-ID order. */
    public List<R5CPU> getCpus() {
        List<R5CPU> result = cpuView;
        if (result == null) {
            synchronized (this) {
                result = cpuView;
                if (result == null) {
                    final List<R5CPU> created = new ArrayList<>(1 + additionalCpus.size());
                    created.add(cpu);
                    created.addAll(additionalCpus);
                    result = Collections.unmodifiableList(created);
                    cpuView = result;
                }
            }
        }
        return result;
    }

    public int getHartCount() {
        return 1 + additionalCpus.size();
    }

    /**
     * Returns a VM-lifetime retired-instruction total. Unlike each hart's architectural
     * minstret CSR, this counter does not move backwards when the guest requests a
     * platform reset and Sedna hard-resets all harts.
     */
    public long getTotalInstructionsRetired() {
        final List<R5CPU> harts = getCpus();
        final long[] retiredBeforeReset = ensureRetiredInstructionTotals(harts.size());
        long total = 0L;
        for (int hartId = 0; hartId < harts.size(); hartId++) {
            total = Math.addExact(total, Math.addExact(
                    retiredBeforeReset[hartId], harts.get(hartId).getInstructionsRetired()));
        }
        return total;
    }

    /** Returns VM-lifetime retired-instruction totals in architectural hart-ID order. */
    public long[] getTotalInstructionsRetiredPerHart() {
        final List<R5CPU> harts = getCpus();
        final long[] retiredBeforeReset = ensureRetiredInstructionTotals(harts.size());
        final long[] totals = new long[harts.size()];
        for (int hartId = 0; hartId < harts.size(); hartId++) {
            totals[hartId] = Math.addExact(
                    retiredBeforeReset[hartId], harts.get(hartId).getInstructionsRetired());
        }
        return totals;
    }

    /** Number of guest-issued SYSCON_RESET operations handled by this board. */
    public long getGuestSystemResetCount() {
        return guestSystemResetCount;
    }

    /** Number of guest-issued SYSCON_POWEROFF operations handled by this board. */
    public long getGuestSystemPowerOffCount() {
        return guestSystemPowerOffCount;
    }

    private long[] ensureRetiredInstructionTotals(final int hartCount) {
        if (retiredInstructionsBeforeReset == null
                || retiredInstructionsBeforeReset.length != hartCount) {
            final long[] resized = new long[hartCount];
            if (retiredInstructionsBeforeReset != null) {
                System.arraycopy(retiredInstructionsBeforeReset, 0, resized, 0,
                        Math.min(retiredInstructionsBeforeReset.length, resized.length));
            }
            retiredInstructionsBeforeReset = resized;
        }
        return retiredInstructionsBeforeReset;
    }

    @Override
    public MemoryMap getMemoryMap() {
        return memoryMap;
    }

    @Override
    public InterruptController getInterruptController() {
        return plic;
    }

    @Override
    public MemoryRangeAllocationStrategy getAllocationStrategy() {
        return allocationStrategy;
    }

    @Override
    public boolean addDevice(final long address, final MemoryMappedDevice device) {
        if (device.getLength() == 0) {
            return false;
        }

        if (devices.contains(device)) {
            // This prevents adding the same device at different addresses. However, that
            // could be circumvented by using a wrapper device, so we save ourselves the
            // additional bookkeeping needed for this here.
            return false;
        }

        if (!memoryMap.addDevice(address, device)) {
            return false;
        }

        final int index = Collections.binarySearch(devices, device, (o1, o2) -> {
            final MappedMemoryRange range1 = memoryMap.getMemoryRange(o1).orElseThrow(AssertionError::new);
            final MappedMemoryRange range2 = memoryMap.getMemoryRange(o2).orElseThrow(AssertionError::new);
            return Long.compareUnsigned(range1.address(), range2.address());
        });
        assert index < 0;

        devices.add(~index, device);

        if (device instanceof Steppable) {
            steppableDevices.add((Steppable) device);
        }

        for (final R5CPU currentCpu : getCpus()) {
            currentCpu.invalidateCaches();
        }

        return true;
    }

    @Override
    public OptionalLong addDevice(final MemoryMappedDevice device) {
        final OptionalLong address = allocationStrategy.findMemoryRange(device, MemoryRangeAllocationStrategy.getMemoryMapIntersectionProvider(memoryMap));
        if (address.isPresent() && addDevice(address.getAsLong(), device)) {
            return address;
        }

        return OptionalLong.empty();
    }

    @Override
    public void removeDevice(final MemoryMappedDevice device) {
        memoryMap.removeDevice(device);
        devices.remove(device);

        if (device instanceof Steppable) {
            steppableDevices.remove(device);
        }

        if (standardOutputDevice == device) {
            standardOutputDevice = null;
        }

        for (final R5CPU currentCpu : getCpus()) {
            currentCpu.invalidateCaches();
        }
    }

    @Override
    public int getInterruptCount() {
        return R5PlatformLevelInterruptController.INTERRUPT_COUNT;
    }

    @Override
    public long getDefaultProgramStart() {
        return R5MemoryRangeAllocationStrategy.PHYSICAL_MEMORY_FIRST;
    }

    @Override
    public void setBootArguments(final String value) {
        if (value != null && value.length() > 64) {
            throw new IllegalArgumentException();
        }
        this.bootargs = value;
    }

    @Override
    public void setStandardOutputDevice(@Nullable final MemoryMappedDevice device) {
        if (device != null && !devices.contains(device)) {
            throw new IllegalArgumentException();
        }
        standardOutputDevice = device;
    }

    public void enableGDB(final int port, final boolean waitForGdb) {
        GDBStub gdbStub;
        try {
            gdbStub = GDBStub.createDefault(cpu.getDebugInterface(), port);
            if (waitForGdb) {
                gdbStub.waitForAttach();
            }
        } catch (final IOException e) {
            e.printStackTrace();
            gdbStub = null;
        }
        this.gdbStub = gdbStub;
    }

    @Override
    public void step(final int cycles) {
        if (!isRunning()) {
            return;
        }

        if (gdbStub != null) {
            gdbStub.poll();
            if (gdbStub.isHalted()) {
                return;
            }
        }

        try {
            for (final Steppable device : steppableDevices) {
                device.step(cycles);
            }
        } catch (final R5SystemResetException e) {
            guestSystemResetCount = Math.addExact(guestSystemResetCount, 1L);
            reset();
            isRestarting = true;
        } catch (final R5SystemPowerOffException e) {
            guestSystemPowerOffCount = Math.addExact(guestSystemPowerOffCount, 1L);
            reset();
            isRunning = false;
        }
    }

    /**
     * Steps a total cycle budget distributed across all configured harts.
     * Peripheral devices advance once using the longest per-hart slice.
     */
    public void stepHarts(final int totalCycles) {
        if (totalCycles < 0) {
            throw new IllegalArgumentException("Cycle budget must not be negative.");
        }
        if (!isRunning() || totalCycles == 0) {
            return;
        }

        if (gdbStub != null) {
            gdbStub.poll();
            if (gdbStub.isHalted()) {
                return;
            }
        }

        try {
            final List<R5CPU> harts = getCpus();
            final int cyclesPerHart = totalCycles / harts.size();
            final int remainder = totalCycles % harts.size();
            final int firstHart = Math.floorMod(nextHartRemainder, harts.size());
            for (int index = 0; index < harts.size(); index++) {
                final int hartId = (firstHart + index) % harts.size();
                harts.get(hartId).step(cyclesPerHart + (index < remainder ? 1 : 0));
            }
            if (remainder > 0) {
                nextHartRemainder = (firstHart + remainder) % harts.size();
            }

            final int peripheralCycles = cyclesPerHart + (remainder > 0 ? 1 : 0);
            if (peripheralCycles > 0) {
                for (final Steppable device : steppableDevices) {
                    if (!(device instanceof R5CPU)) {
                        device.step(peripheralCycles);
                    }
                }
            }
        } catch (final R5SystemResetException e) {
            guestSystemResetCount = Math.addExact(guestSystemResetCount, 1L);
            reset();
            isRestarting = true;
        } catch (final R5SystemPowerOffException e) {
            guestSystemPowerOffCount = Math.addExact(guestSystemPowerOffCount, 1L);
            reset();
            isRunning = false;
        }
    }

    @Override
    public void reset() {
        nextHartRemainder = 0;
        final List<R5CPU> harts = getCpus();
        final long[] retiredBeforeReset = ensureRetiredInstructionTotals(harts.size());
        for (int hartId = 0; hartId < harts.size(); hartId++) {
            final R5CPU currentCpu = harts.get(hartId);
            retiredBeforeReset[hartId] = Math.addExact(
                    retiredBeforeReset[hartId], currentCpu.getInstructionsRetired());
            currentCpu.reset();
        }

        for (final MemoryMappedDevice device : devices) {
            if (device instanceof Resettable) {
                ((Resettable) device).reset();
            }
        }
    }

    public void initialize() throws IllegalStateException, MemoryAccessException {
        initialize(getDefaultProgramStart());
    }

    public void initialize(final long programStart) throws IllegalStateException, MemoryAccessException {
        isRestarting = false;

        final FlattenedDeviceTree fdt = buildDeviceTree().flatten();
        final byte[] dtb = fdt.toDTB();

        OptionalLong fdtAddress = OptionalLong.empty();
        for (final MemoryMappedDevice device : devices) {
            if (device instanceof PhysicalMemory) {
                if (device.getLength() >= dtb.length) {
                    final MappedMemoryRange memoryRange = memoryMap.getMemoryRange(device).orElseThrow(AssertionError::new);

                    final long address = (memoryRange.start + memoryRange.size() - dtb.length) & ~0b111L; // align(8)
                    if (Long.compareUnsigned(address, memoryRange.start) < 0) {
                        continue;
                    }

                    if (fdtAddress.isEmpty() || Long.compareUnsigned(address, fdtAddress.getAsLong()) > 0) {
                        fdtAddress = OptionalLong.of(address);
                    }
                }
            }
        }

        if (fdtAddress.isEmpty()) {
            throw new IllegalStateException("No memory device present that can fit device tree.");
        }

        for (int i = 0; i < dtb.length; i++) {
            memoryMap.store(fdtAddress.getAsLong() + i, dtb[i], Sizes.SIZE_8_LOG2);
        }

        final ByteBuffer data = flash.getData();
        data.clear();

        final int auipc = 0b0010111;
        final int ld = 0b011_00000_0000011;
        final int jalr = 0b1100111;

        final int rd_t0 = 5 << 7;
        final int rd_a1 = 11 << 7;
        final int rs1_t0 = 5 << 15;

        final int imm_fdtAddressOffset = 0x10 << 20;
        final int imm_programStartOffset = 0x18 << 20;

        // 0x0000  auipc t0, 0 ; x5 = pc
        data.putInt(auipc | rd_t0);

        // 0x0004  ld a1, 8(t0) ; a1 = *(t0 + 8) = fdtAddress
        data.putInt(ld | rd_a1 | rs1_t0 | imm_fdtAddressOffset);

        // 0x0008  ld t0, 12(t0) ; t0 = *(t0 + 12) = programStart
        data.putInt(ld | rd_t0 | rs1_t0 | imm_programStartOffset);

        // 0x000C  jalr t0 ; jump to firmware
        data.putInt(jalr | rs1_t0);

        // 0x0010  fdtAddress
        data.putLong(fdtAddress.getAsLong());
        // 0x0018  programStart
        data.putLong(programStart);
    }

    private DeviceTree buildDeviceTree() {
        final DeviceTree root = DeviceTreeRegistry.create(memoryMap);
        root
                .addProp(DevicePropertyNames.NUM_ADDRESS_CELLS, 2)
                .addProp(DevicePropertyNames.NUM_SIZE_CELLS, 2)
                .addProp(DevicePropertyNames.COMPATIBLE, "riscv-sedna", "riscv-virtio")
                .addProp(DevicePropertyNames.MODEL, "riscv-virtio,sedna");

        final List<R5CPU> guestCpus = getCpus();
        root.putChild(DeviceNames.CPUS, cpusNode -> {
            cpusNode
                    .addProp(DevicePropertyNames.NUM_ADDRESS_CELLS, 1)
                    .addProp(DevicePropertyNames.NUM_SIZE_CELLS, 0)
                    .addProp(DevicePropertyNames.TIMEBASE_FREQUENCY, rtc.getFrequency());

            cpusNode.putChild("cpu-map", cpuMap -> cpuMap.putChild("cluster0", cluster -> {
                for (int hartId = 0; hartId < guestCpus.size(); hartId++) {
                    final int currentHartId = hartId;
                    cluster.putChild("core" + hartId,
                            core -> core.addProp("cpu", root.getPHandle(guestCpus.get(currentHartId))));
                }
            }));

            for (int hartId = 0; hartId < guestCpus.size(); hartId++) {
                final int currentHartId = hartId;
                final R5CPU currentCpu = guestCpus.get(hartId);
                cpusNode.putChild(DeviceNames.CPU, (long) hartId, cpuNode -> cpuNode
                        .addProp(DevicePropertyNames.DEVICE_TYPE, DeviceNames.CPU)
                        .addProp(DevicePropertyNames.REG, currentHartId)
                        .addProp(DevicePropertyNames.STATUS, "okay")
                        .addProp(DevicePropertyNames.COMPATIBLE, "riscv")
                        .addProp("riscv,isa", getISAString(currentCpu))
                        .addProp(DevicePropertyNames.MMU_TYPE, "riscv,sv48")
                        .addProp(DevicePropertyNames.CLOCK_FREQUENCY, currentCpu.getFrequency())
                        .putChild(DeviceNames.INTERRUPT_CONTROLLER, ic -> ic
                                .addProp(DevicePropertyNames.NUM_INTERRUPT_CELLS, 1)
                                .addProp(DevicePropertyNames.INTERRUPT_CONTROLLER)
                                .addProp(DevicePropertyNames.COMPATIBLE, "riscv,cpu-intc")
                                .addProp(DevicePropertyNames.PHANDLE, ic.getPHandle(currentCpu))));
            }
        });

        root.putChild("soc", soc -> soc
                .addProp(DevicePropertyNames.NUM_ADDRESS_CELLS, 2)
                .addProp(DevicePropertyNames.NUM_SIZE_CELLS, 2)
                .addProp(DevicePropertyNames.COMPATIBLE, "simple-bus")
                .addProp(DevicePropertyNames.RANGES));

        for (final MemoryMappedDevice device : devices) {
            final DeviceTree node = DeviceTreeRegistry.visit(root, memoryMap, device);
            if (node != null && device == standardOutputDevice) {
                root.putChild("chosen", chosen -> chosen
                        .addProp("stdout-path", node.getPath()));
            }
        }

        if (bootargs != null) {
            root.putChild("chosen", chosen -> chosen
                    .addProp("bootargs", bootargs));
        }

        return root;
    }

    private static String getISAString(final R5CPU cpu) {
        final StringBuilder isa = new StringBuilder("rv64");
        for (final char i : R5.CANONICAL_ISA_ORDER.toCharArray()) {
            if ((cpu.getISA() & (1L << (Character.toLowerCase(i) - 'a'))) != 0) {
                isa.append(Character.toLowerCase(i));
            }
        }
        return isa.toString();
    }
}
