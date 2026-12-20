package li.cil.sedna.riscv.devicetree;

import li.cil.sedna.api.device.Device;
import li.cil.sedna.api.device.InterruptController;
import li.cil.sedna.api.device.MemoryMappedDevice;
import li.cil.sedna.api.devicetree.DeviceNames;
import li.cil.sedna.api.devicetree.DevicePropertyNames;
import li.cil.sedna.api.devicetree.DeviceTree;
import li.cil.sedna.api.devicetree.DeviceTreeProvider;
import li.cil.sedna.api.memory.MappedMemoryRange;
import li.cil.sedna.api.memory.MemoryMap;
import li.cil.sedna.riscv.R5;
import li.cil.sedna.riscv.device.R5PlatformLevelInterruptController;

import java.util.Optional;

public final class R5PlatformLevelInterruptControllerProvider implements DeviceTreeProvider {
    @Override
    public Optional<String> getName(final Device device) {
        return Optional.of("plic");
    }

    @Override
    public Optional<DeviceTree> createNode(final DeviceTree root, final MemoryMap memoryMap, final Device device, final String deviceName) {
        final Optional<MappedMemoryRange> range = memoryMap.getMemoryRange((MemoryMappedDevice) device);
        return range.map(r -> root.find("/soc").getChild(deviceName, r.address()));
    }

    @Override
    public void visit(final DeviceTree node, final MemoryMap memoryMap, final Device device) {
        node
                .addProp("#address-cells", 0)
                .addProp("#interrupt-cells", 1)
                .addProp(DeviceNames.INTERRUPT_CONTROLLER)
                .addProp(DevicePropertyNames.COMPATIBLE, "riscv,plic0")
                .addProp("riscv,ndev", R5PlatformLevelInterruptController.INTERRUPT_COUNT)
                .addProp(DevicePropertyNames.PHANDLE, node.getPHandle(device));

        if (device instanceof R5PlatformLevelInterruptController plic) {
            final Object[] interruptsExtended = new Object[plic.getHartCount() * 4];
            for (int hartId = 0; hartId < plic.getHartCount(); hartId++) {
                final InterruptController hart = plic.getHartInterruptController(hartId);
                if (hart == null) {
                    throw new IllegalStateException("PLIC hart " + hartId + " has no interrupt controller.");
                }
                final int index = hartId * 4;
                interruptsExtended[index] = node.getPHandle(hart);
                interruptsExtended[index + 1] = R5.MEIP_SHIFT;
                interruptsExtended[index + 2] = node.getPHandle(hart);
                interruptsExtended[index + 3] = R5.SEIP_SHIFT;
            }
            node.addProp("interrupts-extended", interruptsExtended);
        }
    }
}
