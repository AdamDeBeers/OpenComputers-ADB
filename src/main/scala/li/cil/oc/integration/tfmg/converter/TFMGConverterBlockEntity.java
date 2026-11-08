package li.cil.oc.integration.tfmg.converter;

import com.drmangotea.tfmg.content.electricity.base.ElectricBlockEntity;
import com.google.common.collect.ImmutableList;
import com.simibubi.create.api.equipment.goggles.IHaveGoggleInformation;
import com.simibubi.create.foundation.blockEntity.SmartBlockEntity;
import com.simibubi.create.foundation.blockEntity.behaviour.BlockEntityBehaviour;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueBoxTransform;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsBoard;
import com.simibubi.create.foundation.blockEntity.behaviour.ValueSettingsFormatter;
import com.simibubi.create.foundation.blockEntity.behaviour.scrollValue.ScrollValueBehaviour;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.capabilities.BlockCapabilityCache;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.energy.IEnergyStorage;

/**
 * TFMG electrical consumer that turns the power it draws into Forge Energy, buffers it and
 * pushes it into the energy storage on its output side.
 *
 * The converter draws a load of {@code demand * FE_TO_WATTS} watts, the same FE to watt ratio
 * TFMG uses for FE output of cable hubs. TFMG has no partial supply: once the network's total
 * load exceeds its generation, every member is flagged as undersupplied. The demand is
 * therefore sized to the network's spare generation (headroom) instead of always requesting
 * the configured maximum, and it is only re-evaluated every {@link #DEMAND_INTERVAL} ticks
 * because every change of the load makes TFMG recalculate the whole network.
 *
 * Networks fed through a transformer report a generation that tracks their own load, so their
 * headroom cannot be measured locally. There the demand is probed: it grows slowly and is
 * halved whenever the network becomes undersupplied, followed by a short back-off.
 */
public class TFMGConverterBlockEntity extends ElectricBlockEntity implements IHaveGoggleInformation {
    public static final int CAPACITY = 200_000;
    public static final int DEFAULT_MAX_TRANSFER = 1_000;
    public static final int FE_TO_WATTS = 11;

    private static final float RESUME_FRACTION = 0.75F;
    // Share of the measured headroom the converter may claim, leaving a margin for
    // fluctuating consumers.
    private static final float HEADROOM_FRACTION = 0.9F;
    private static final int DEMAND_INTERVAL = 20;
    // Increases smaller than this (or 5% of the current demand) are deferred to avoid
    // recalculating the network for negligible gains.
    private static final int MIN_DEMAND_STEP = 5;
    private static final int PROBE_STEP_MIN = 10;
    private static final int UNDERSUPPLY_BACKOFF_TICKS = 100;
    private static final int RATE_WINDOW_TICKS = 20;
    private static final int CLIENT_SYNC_INTERVAL = 10;

    // Settings board rows, each covering 0..BOARD_MAX in steps of the row's multiplier.
    private static final int BOARD_MAX = 100;
    private static final int[] ROW_MULTIPLIERS = {1, 10, 100};
    private static final int MAX_TRANSFER_LIMIT = BOARD_MAX * ROW_MULTIPLIERS[ROW_MULTIPLIERS.length - 1];

    public enum Status {
        NOT_CONNECTED(ChatFormatting.RED),
        DISABLED(ChatFormatting.DARK_GRAY),
        UNDERSUPPLIED(ChatFormatting.RED),
        BUFFER_FULL(ChatFormatting.YELLOW),
        NO_HEADROOM(ChatFormatting.GOLD),
        LIMITED(ChatFormatting.YELLOW),
        CONVERTING(ChatFormatting.GREEN);

        private final ChatFormatting color;

        Status(final ChatFormatting color) {
            this.color = color;
        }

        Component describe() {
            return Component.translatable("opencomputers.tfmg_converter.status." + name().toLowerCase()).withStyle(color);
        }
    }

    private final OutputEnergyStorage output = new OutputEnergyStorage();

    private MaxTransferBehaviour maxTransfer;
    private BlockCapabilityCache<IEnergyStorage, Direction> target;

    // Server-side state.
    private boolean wantsEnergy = true;
    private int probeLimit = MAX_TRANSFER_LIMIT;
    private int backoffTicks;
    private int demandTimer;
    private int rateTimer;
    private int receivedInWindow;
    private int pushedInWindow;
    private int lastSyncHash;

    // Server-side state that is also synced to clients for the goggle tooltip.
    private int energy;
    private int demand;
    private float receivedRate;
    private float pushedRate;
    private int voltage;
    private int headroom;
    private boolean fedThroughTransformer;
    private Status status = Status.NOT_CONNECTED;

    public TFMGConverterBlockEntity(final BlockPos pos, final BlockState state) {
        this(TFMGConverterContent.BLOCK_ENTITY.get(), pos, state);
    }

    public TFMGConverterBlockEntity(final BlockEntityType<?> type, final BlockPos pos, final BlockState state) {
        super(type, pos, state);
    }

    @Override
    public void addBehaviours(final List<BlockEntityBehaviour> behaviours) {
        super.addBehaviours(behaviours);
        maxTransfer = new MaxTransferBehaviour(this);
        maxTransfer.between(0, MAX_TRANSFER_LIMIT);
        // Assigned directly: setValue() would sync to clients while the block entity is still
        // being constructed.
        maxTransfer.value = DEFAULT_MAX_TRANSFER;
        maxTransfer.withFormatter(TFMGConverterBlockEntity::formatCompact);
        behaviours.add(maxTransfer);
    }

    public Direction getOutputSide() {
        return getBlockState().getValue(TFMGConverterBlock.FACING);
    }

    public int getMaxTransfer() {
        return maxTransfer == null ? DEFAULT_MAX_TRANSFER : maxTransfer.getValue();
    }

    /**
     * Turns the converter to a new facing and rebuilds its TFMG network membership, the same
     * way breaking and placing the block would.
     */
    public void reorient(final Direction newFacing) {
        if (level == null || level.isClientSide() || newFacing == getOutputSide()) {
            return;
        }
        // Detach from the network on the old input side while the old facing is still in place.
        onRemoved();
        getData().destroyed = false;
        setDemand(0);
        target = null;
        // The state change makes the block call onPlaced(), connecting the new input side.
        level.setBlock(worldPosition, getBlockState().setValue(TFMGConverterBlock.FACING, newFacing), 3);
    }

    // --------------------------------------------------------------------- //
    // TFMG electricity

    @Override
    public boolean hasElectricitySlot(final Direction direction) {
        return direction == getOutputSide().getOpposite();
    }

    // Load resistance chosen so that V^2 / R equals the requested power at the current voltage.
    @Override
    public float resistance() {
        final int volts = getData().getVoltage();
        if (demand > 0 && volts > 0) {
            return (float) volts * volts / (float) (demand * FE_TO_WATTS);
        }
        return super.resistance();
    }

    @Override
    public int getMaxVoltage() {
        return 5000;
    }

    private void setDemand(final int newDemand) {
        if (newDemand != demand) {
            demand = newDemand;
            setChanged();
        }
    }

    // Spare generation of the network in watts, not counting this converter's own load.
    private float measureHeadroom() {
        final float ownUsage = getPowerUsage();
        final float otherUsage = getNetworkPowerUsage() - ownUsage;
        return getData().networkPowerGeneration - otherUsage;
    }

    // --------------------------------------------------------------------- //
    // Ticking

    @Override
    public void tick() {
        super.tick();
        if (level == null || level.isClientSide()) {
            return;
        }

        if (backoffTicks > 0) {
            backoffTicks--;
        }

        voltage = getData().getVoltage();
        final boolean connected = voltage > 0;
        final boolean undersupplied = getData().notEnoughPower;

        // TFMG flags the whole network when it is overloaded, so drop the load right away and
        // remember a lower limit for the next attempt.
        if (undersupplied && demand > 0) {
            probeLimit = demand / 2;
            backoffTicks = UNDERSUPPLY_BACKOFF_TICKS;
            setDemand(0);
        }

        if (energy >= CAPACITY) {
            wantsEnergy = false;
        } else if (energy <= CAPACITY * RESUME_FRACTION) {
            wantsEnergy = true;
        }
        if (!wantsEnergy || demand > getMaxTransfer()) {
            setDemand(wantsEnergy ? getMaxTransfer() : 0);
        }

        if (++demandTimer >= DEMAND_INTERVAL) {
            demandTimer = 0;
            updateDemand(connected, undersupplied);
        }

        if (demand > 0 && connected && !undersupplied) {
            final int produced = Math.min(demand, CAPACITY - energy);
            if (produced > 0) {
                energy += produced;
                receivedInWindow += produced;
                setChanged();
            }
        }

        pushToTarget();

        if (++rateTimer >= RATE_WINDOW_TICKS) {
            receivedRate = (float) receivedInWindow / rateTimer;
            pushedRate = (float) pushedInWindow / rateTimer;
            receivedInWindow = 0;
            pushedInWindow = 0;
            rateTimer = 0;
        }

        status = computeStatus(connected, undersupplied);
        syncToClient();
    }

    private void updateDemand(final boolean connected, final boolean undersupplied) {
        fedThroughTransformer = getData().getsOutsidePower;
        headroom = connected ? Math.round(measureHeadroom()) : 0;

        if (!connected || undersupplied || backoffTicks > 0 || !wantsEnergy) {
            setDemand(0);
            return;
        }

        probeLimit = Math.min(MAX_TRANSFER_LIMIT, probeLimit + Math.max(PROBE_STEP_MIN, probeLimit / 10));

        final int wanted = getMaxTransfer();
        int newDemand = Math.min(wanted, probeLimit);
        if (!fedThroughTransformer) {
            final int affordable = (int) (Math.max(0, headroom) * HEADROOM_FRACTION / FE_TO_WATTS);
            newDemand = Math.min(newDemand, affordable);
        }

        if (newDemand < demand
                || newDemand == wanted
                || newDemand - demand >= Math.max(MIN_DEMAND_STEP, demand / 20)) {
            setDemand(newDemand);
        }
    }

    private Status computeStatus(final boolean connected, final boolean undersupplied) {
        if (!connected) {
            return Status.NOT_CONNECTED;
        }
        if (getMaxTransfer() <= 0) {
            return Status.DISABLED;
        }
        if (undersupplied || backoffTicks > 0) {
            return Status.UNDERSUPPLIED;
        }
        if (!wantsEnergy) {
            return Status.BUFFER_FULL;
        }
        if (demand <= 0) {
            return Status.NO_HEADROOM;
        }
        if (demand < getMaxTransfer()) {
            return Status.LIMITED;
        }
        return Status.CONVERTING;
    }

    private void pushToTarget() {
        if (energy <= 0) {
            return;
        }
        final IEnergyStorage storage = getTarget();
        if (storage == null || !storage.canReceive()) {
            return;
        }
        final int accepted = storage.receiveEnergy(Math.min(energy, getMaxTransfer()), false);
        if (accepted > 0) {
            final int removed = Math.min(accepted, energy);
            energy -= removed;
            pushedInWindow += removed;
            setChanged();
        }
    }

    private IEnergyStorage getTarget() {
        if (target == null) {
            if (!(level instanceof ServerLevel serverLevel)) {
                return null;
            }
            final Direction side = getOutputSide();
            target = BlockCapabilityCache.create(Capabilities.EnergyStorage.BLOCK, serverLevel,
                    worldPosition.relative(side), side.getOpposite());
        }
        return target.getCapability();
    }

    private void syncToClient() {
        if (level.getGameTime() % CLIENT_SYNC_INTERVAL != 0) {
            return;
        }
        int hash = energy;
        hash = 31 * hash + demand;
        hash = 31 * hash + Float.floatToIntBits(receivedRate);
        hash = 31 * hash + Float.floatToIntBits(pushedRate);
        hash = 31 * hash + voltage;
        hash = 31 * hash + headroom;
        hash = 31 * hash + (fedThroughTransformer ? 1 : 0);
        hash = 31 * hash + status.ordinal();
        if (hash != lastSyncHash) {
            lastSyncHash = hash;
            sendData();
        }
    }

    // --------------------------------------------------------------------- //
    // Forge Energy

    // Exposed on the output side only, so TFMG hubs and connectors on the network side do not
    // push their own FE output into the converter. The null side is for inspection tools.
    public IEnergyStorage getEnergyCapability(final Direction side) {
        return side == null || side == getOutputSide() ? output : null;
    }

    private final class OutputEnergyStorage implements IEnergyStorage {
        @Override
        public int receiveEnergy(final int maxReceive, final boolean simulate) {
            return 0;
        }

        @Override
        public int extractEnergy(final int maxExtract, final boolean simulate) {
            final int extracted = Mth.clamp(Math.min(maxExtract, getMaxTransfer()), 0, energy);
            if (!simulate && extracted > 0) {
                energy -= extracted;
                pushedInWindow += extracted;
                setChanged();
            }
            return extracted;
        }

        @Override
        public int getEnergyStored() {
            return energy;
        }

        @Override
        public int getMaxEnergyStored() {
            return CAPACITY;
        }

        @Override
        public boolean canExtract() {
            return true;
        }

        @Override
        public boolean canReceive() {
            return false;
        }
    }

    // --------------------------------------------------------------------- //
    // Persistence

    // The demand is not persisted: it starts at zero after loading and is re-derived from the
    // network's headroom once the network has been rebuilt.
    @Override
    protected void write(final CompoundTag tag, final HolderLookup.Provider registries, final boolean clientPacket) {
        super.write(tag, registries, clientPacket);
        tag.putInt("Energy", energy);
        if (clientPacket) {
            tag.putInt("Demand", demand);
            tag.putFloat("Received", receivedRate);
            tag.putFloat("Pushed", pushedRate);
            tag.putInt("Voltage", voltage);
            tag.putInt("Headroom", headroom);
            tag.putBoolean("FedThroughTransformer", fedThroughTransformer);
            tag.putByte("Status", (byte) status.ordinal());
        } else {
            tag.putBoolean("WantsEnergy", wantsEnergy);
            tag.putInt("ProbeLimit", probeLimit);
            tag.putInt("Backoff", backoffTicks);
        }
    }

    @Override
    protected void read(final CompoundTag tag, final HolderLookup.Provider registries, final boolean clientPacket) {
        super.read(tag, registries, clientPacket);
        energy = Mth.clamp(tag.getInt("Energy"), 0, CAPACITY);
        if (clientPacket) {
            demand = tag.getInt("Demand");
            receivedRate = tag.getFloat("Received");
            pushedRate = tag.getFloat("Pushed");
            voltage = tag.getInt("Voltage");
            headroom = tag.getInt("Headroom");
            fedThroughTransformer = tag.getBoolean("FedThroughTransformer");
            final int ordinal = tag.getByte("Status");
            status = Status.values()[Mth.clamp(ordinal, 0, Status.values().length - 1)];
        } else {
            wantsEnergy = !tag.contains("WantsEnergy") || tag.getBoolean("WantsEnergy");
            probeLimit = tag.contains("ProbeLimit") ? tag.getInt("ProbeLimit") : MAX_TRANSFER_LIMIT;
            backoffTicks = tag.getInt("Backoff");
        }
    }

    // --------------------------------------------------------------------- //
    // Goggle tooltip

    // Everything shown here is computed on the server and synced, since the client does not
    // run the TFMG network logic.
    @Override
    public boolean addToGoggleTooltip(final List<Component> tooltip, final boolean isPlayerSneaking) {
        tooltip.add(Component.literal("    ").append(Component.translatable("block.opencomputers.tfmg_converter")));
        line(tooltip, status.describe());
        line(tooltip, Component.translatable("opencomputers.tfmg_converter.voltage", voltage)
                .withStyle(ChatFormatting.GRAY));
        line(tooltip, Component.translatable("opencomputers.tfmg_converter.input",
                        formatRate(receivedRate), String.format("%,d", demand * FE_TO_WATTS))
                .withStyle(ChatFormatting.GRAY));
        line(tooltip, Component.translatable("opencomputers.tfmg_converter.output", formatRate(pushedRate))
                .withStyle(ChatFormatting.GRAY));
        if (voltage > 0) {
            line(tooltip, fedThroughTransformer
                    ? Component.translatable("opencomputers.tfmg_converter.headroom.transformer").withStyle(ChatFormatting.DARK_GRAY)
                    : Component.translatable("opencomputers.tfmg_converter.headroom", String.format("%,d", headroom))
                    .withStyle(ChatFormatting.GRAY));
        }
        line(tooltip, Component.translatable("opencomputers.tfmg_converter.stored",
                        String.format("%,d", energy), String.format("%,d", CAPACITY))
                .withStyle(ChatFormatting.GRAY));
        line(tooltip, Component.translatable("opencomputers.tfmg_converter.max_transfer.value",
                        String.format("%,d", getMaxTransfer()), String.format("%,d", getMaxTransfer() * FE_TO_WATTS))
                .withStyle(ChatFormatting.GRAY));
        if (status == Status.NOT_CONNECTED) {
            line(tooltip, Component.translatable("opencomputers.tfmg_converter.hint.not_connected")
                    .withStyle(ChatFormatting.DARK_GRAY));
        }
        return true;
    }

    private static void line(final List<Component> tooltip, final Component content) {
        tooltip.add(Component.literal("     ").append(content));
    }

    private static String formatRate(final float rate) {
        return rate >= 100 || rate == Math.floor(rate)
                ? String.format("%,d", Math.round(rate))
                : String.format("%.1f", rate);
    }

    private static String formatCompact(final int value) {
        if (value < 1000) {
            return Integer.toString(value);
        }
        final int tenths = value / 100;
        return tenths % 10 == 0 ? (tenths / 10) + "k" : (tenths / 10) + "." + (tenths % 10) + "k";
    }

    // --------------------------------------------------------------------- //
    // Max transfer setting

    /**
     * Scroll value with one settings board row per step size, so values up to
     * {@link #MAX_TRANSFER_LIMIT} FE/t can be selected without a very long single row.
     */
    private static final class MaxTransferBehaviour extends ScrollValueBehaviour {
        MaxTransferBehaviour(final SmartBlockEntity be) {
            super(Component.translatable("opencomputers.tfmg_converter.max_transfer"), be, new SideValueBox());
        }

        @Override
        public ValueSettingsBoard createBoard(final Player player, final BlockHitResult hitResult) {
            final ImmutableList.Builder<Component> rows = ImmutableList.builder();
            for (final int multiplier : ROW_MULTIPLIERS) {
                rows.add(Component.translatable("opencomputers.tfmg_converter.step", multiplier));
            }
            return new ValueSettingsBoard(label, BOARD_MAX, 10, rows.build(),
                    new ValueSettingsFormatter(settings -> Component.literal(
                            String.format("%,d FE/t", settings.value() * ROW_MULTIPLIERS[settings.row()]))));
        }

        @Override
        public void setValueSettings(final Player player, final ValueSettings settings, final boolean ctrlDown) {
            final int row = Mth.clamp(settings.row(), 0, ROW_MULTIPLIERS.length - 1);
            final int newValue = settings.value() * ROW_MULTIPLIERS[row];
            if (newValue == getValue()) {
                return;
            }
            setValue(newValue);
            playFeedbackSound(this);
        }

        // Picks the finest row that can represent the current value exactly.
        @Override
        public ValueSettings getValueSettings() {
            final int current = getValue();
            for (int row = 0; row < ROW_MULTIPLIERS.length; row++) {
                final int multiplier = ROW_MULTIPLIERS[row];
                if (current % multiplier == 0 && current / multiplier <= BOARD_MAX) {
                    return new ValueSettings(row, current / multiplier);
                }
            }
            final int last = ROW_MULTIPLIERS.length - 1;
            return new ValueSettings(last, Math.min(BOARD_MAX, current / ROW_MULTIPLIERS[last]));
        }
    }

    /**
     * Shows the setting on the two horizontal sides that carry no connection, in front of the
     * coil housings.
     */
    private static final class SideValueBox extends ValueBoxTransform.Sided {
        @Override
        protected Vec3 getSouthLocation() {
            return new Vec3(8 / 16.0, 10 / 16.0, 11.5 / 16.0);
        }

        @Override
        protected boolean isSideActive(final BlockState state, final Direction direction) {
            final Direction facing = state.getValue(TFMGConverterBlock.FACING);
            return direction.getAxis().isHorizontal() && direction.getAxis() != facing.getAxis();
        }
    }
}
