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
 * The converter draws a constant load of {@code maxTransfer * FE_TO_WATTS} watts while it is
 * filling its buffer, the same FE to watt ratio TFMG uses for FE output of cable hubs. The load
 * is switched with hysteresis (stop when full, resume below {@link #RESUME_FRACTION}) so the
 * network is not recalculated on every tick. If drawing the load leaves the network
 * undersupplied, the converter backs off for {@link #UNDERSUPPLY_BACKOFF_TICKS} ticks so the
 * rest of the network can recover.
 */
public class TFMGConverterBlockEntity extends ElectricBlockEntity implements IHaveGoggleInformation {
    public static final int CAPACITY = 200_000;
    public static final int DEFAULT_MAX_TRANSFER = 1_000;
    public static final int FE_TO_WATTS = 11;

    private static final float RESUME_FRACTION = 0.75F;
    private static final int UNDERSUPPLY_BACKOFF_TICKS = 100;
    private static final int CLIENT_SYNC_INTERVAL = 10;

    // Settings board rows, each covering 0..BOARD_MAX in steps of the row's multiplier.
    private static final int BOARD_MAX = 100;
    private static final int[] ROW_MULTIPLIERS = {1, 10, 100};
    private static final int MAX_TRANSFER_LIMIT = BOARD_MAX * ROW_MULTIPLIERS[ROW_MULTIPLIERS.length - 1];

    private final OutputEnergyStorage output = new OutputEnergyStorage();

    private MaxTransferBehaviour maxTransfer;
    private BlockCapabilityCache<IEnergyStorage, Direction> target;

    private int energy;
    private boolean drawing;
    private int backoffTicks;
    private int lastSyncedEnergy = -1;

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

    // --------------------------------------------------------------------- //
    // TFMG electricity

    @Override
    public boolean hasElectricitySlot(final Direction direction) {
        return direction == getOutputSide().getOpposite();
    }

    // Load resistance chosen so that V^2 / R equals the requested power at the current voltage.
    @Override
    public float resistance() {
        final int demand = getDemand();
        final int voltage = getData().getVoltage();
        if (demand > 0 && voltage > 0) {
            return (float) voltage * voltage / (float) (demand * FE_TO_WATTS);
        }
        return super.resistance();
    }

    @Override
    public int getMaxVoltage() {
        return 5000;
    }

    private int getDemand() {
        return drawing ? getMaxTransfer() : 0;
    }

    // --------------------------------------------------------------------- //
    // Ticking

    @Override
    public void tick() {
        super.tick();
        if (level == null || level.isClientSide()) {
            return;
        }

        updateDrawing();
        generate();
        pushToTarget();
        syncToClient();
    }

    private void updateDrawing() {
        if (backoffTicks > 0) {
            backoffTicks--;
        }

        final boolean undersupplied = getData().notEnoughPower;
        if (drawing) {
            if (undersupplied) {
                drawing = false;
                backoffTicks = UNDERSUPPLY_BACKOFF_TICKS;
            } else if (energy >= CAPACITY || getMaxTransfer() <= 0) {
                drawing = false;
            }
        } else if (!undersupplied
                && backoffTicks == 0
                && getMaxTransfer() > 0
                && energy <= CAPACITY * RESUME_FRACTION) {
            drawing = true;
        }
    }

    private void generate() {
        if (!drawing || getData().notEnoughPower || getData().getVoltage() <= 0) {
            return;
        }
        final int produced = Math.min(getMaxTransfer(), CAPACITY - energy);
        if (produced > 0) {
            energy += produced;
            setChanged();
        }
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
            energy -= Math.min(accepted, energy);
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
        if (level.getGameTime() % CLIENT_SYNC_INTERVAL == 0 && energy != lastSyncedEnergy) {
            lastSyncedEnergy = energy;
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

    @Override
    protected void write(final CompoundTag tag, final HolderLookup.Provider registries, final boolean clientPacket) {
        super.write(tag, registries, clientPacket);
        tag.putInt("Energy", energy);
        tag.putBoolean("Drawing", drawing);
        if (!clientPacket) {
            tag.putInt("Backoff", backoffTicks);
        }
    }

    @Override
    protected void read(final CompoundTag tag, final HolderLookup.Provider registries, final boolean clientPacket) {
        super.read(tag, registries, clientPacket);
        energy = Mth.clamp(tag.getInt("Energy"), 0, CAPACITY);
        drawing = tag.getBoolean("Drawing");
        if (!clientPacket) {
            backoffTicks = tag.getInt("Backoff");
        }
    }

    // --------------------------------------------------------------------- //
    // Goggle tooltip

    @Override
    public boolean addToGoggleTooltip(final List<Component> tooltip, final boolean isPlayerSneaking) {
        tooltip.add(Component.literal("    ").append(Component.translatable("block.opencomputers.tfmg_converter")));
        tooltip.add(Component.literal("     ")
                .append(Component.translatable("opencomputers.tfmg_converter.stored",
                        String.format("%,d", energy), String.format("%,d", CAPACITY)))
                .withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.literal("     ")
                .append(Component.translatable("opencomputers.tfmg_converter.max_transfer.value",
                        String.format("%,d", getMaxTransfer())))
                .withStyle(ChatFormatting.GRAY));

        final Component status;
        if (getData().notEnoughPower || backoffTicks > 0) {
            status = Component.translatable("opencomputers.tfmg_converter.status.undersupplied").withStyle(ChatFormatting.RED);
        } else if (drawing) {
            status = Component.translatable("opencomputers.tfmg_converter.status.converting").withStyle(ChatFormatting.GREEN);
        } else {
            status = Component.translatable("opencomputers.tfmg_converter.status.idle").withStyle(ChatFormatting.DARK_GRAY);
        }
        tooltip.add(Component.literal("     ").append(status));
        return true;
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
