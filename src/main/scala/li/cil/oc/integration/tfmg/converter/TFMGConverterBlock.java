package li.cil.oc.integration.tfmg.converter;

import com.drmangotea.tfmg.content.electricity.base.IElectric;
import com.mojang.serialization.MapCodec;
import com.simibubi.create.content.equipment.wrench.IWrenchable;
import com.simibubi.create.foundation.block.IBE;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.neoforged.neoforge.capabilities.Capabilities;

/**
 * Converts TFMG electricity into Forge Energy.
 *
 * {@link #FACING} points at the Forge Energy output side; the opposite side is the only side
 * that connects to the TFMG electrical network.
 */
public class TFMGConverterBlock extends HorizontalDirectionalBlock implements IBE<TFMGConverterBlockEntity>, IWrenchable {
    public static final MapCodec<TFMGConverterBlock> CODEC = simpleCodec(TFMGConverterBlock::new);

    public TFMGConverterBlock(final Properties properties) {
        super(properties);
        registerDefaultState(stateDefinition.any().setValue(FACING, Direction.NORTH));
    }

    @Override
    protected MapCodec<? extends HorizontalDirectionalBlock> codec() {
        return CODEC;
    }

    @Override
    protected void createBlockStateDefinition(final StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING);
    }

    /**
     * Orients the converter from its surroundings, so it works regardless of which neighbour
     * the player clicked: the input side turns towards a TFMG block that can connect to it,
     * otherwise the output side turns towards a clicked energy storage. Without either, the
     * output side faces away from the player.
     */
    @Override
    public BlockState getStateForPlacement(final BlockPlaceContext context) {
        final Level level = context.getLevel();
        final BlockPos pos = context.getClickedPos();
        final Direction clickedFace = context.getClickedFace();

        if (clickedFace.getAxis().isHorizontal()) {
            final BlockPos against = pos.relative(clickedFace.getOpposite());
            if (connectsElectrically(level, against, clickedFace)) {
                return defaultBlockState().setValue(FACING, clickedFace);
            }
            if (level.getCapability(Capabilities.EnergyStorage.BLOCK, against, clickedFace) != null) {
                return defaultBlockState().setValue(FACING, clickedFace.getOpposite());
            }
        }

        for (final Direction direction : Direction.Plane.HORIZONTAL) {
            if (connectsElectrically(level, pos.relative(direction), direction.getOpposite())) {
                return defaultBlockState().setValue(FACING, direction.getOpposite());
            }
        }

        return defaultBlockState().setValue(FACING, context.getHorizontalDirection());
    }

    // Whether the TFMG block at the given position accepts a connection on the given side.
    private static boolean connectsElectrically(final Level level, final BlockPos pos, final Direction side) {
        return level.getBlockEntity(pos) instanceof IElectric electric && electric.hasElectricitySlot(side);
    }

    @Override
    protected void onPlace(final BlockState state, final Level level, final BlockPos pos, final BlockState oldState, final boolean movedByPiston) {
        super.onPlace(state, level, pos, oldState, movedByPiston);
        withBlockEntityDo(level, pos, IElectric::onPlaced);
    }

    @Override
    protected void onRemove(final BlockState state, final Level level, final BlockPos pos, final BlockState newState, final boolean movedByPiston) {
        IBE.onRemove(state, level, pos, newState);
    }

    // Rotates clockwise. The block entity detaches from the network on the old input side
    // before the facing changes, so the connection moves with the input side.
    @Override
    public InteractionResult onWrenched(final BlockState state, final UseOnContext context) {
        final Level level = context.getLevel();
        if (level.isClientSide()) {
            return InteractionResult.SUCCESS;
        }
        final BlockPos pos = context.getClickedPos();
        withBlockEntityDo(level, pos, be -> be.reorient(state.getValue(FACING).getClockWise()));
        IWrenchable.playRotateSound(level, pos);
        return InteractionResult.SUCCESS;
    }

    @Override
    public Class<TFMGConverterBlockEntity> getBlockEntityClass() {
        return TFMGConverterBlockEntity.class;
    }

    @Override
    public BlockEntityType<? extends TFMGConverterBlockEntity> getBlockEntityType() {
        return TFMGConverterContent.BLOCK_ENTITY.get();
    }
}
