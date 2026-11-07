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

    // The output side faces away from the player, so placing the converter while looking at
    // the target energy storage connects it to that storage.
    @Override
    public BlockState getStateForPlacement(final BlockPlaceContext context) {
        return defaultBlockState().setValue(FACING, context.getHorizontalDirection());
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

    // Rotating in place would leave the TFMG network connection on the old side, so the
    // wrench only picks the block up (sneak) and never rotates it.
    @Override
    public InteractionResult onWrenched(final BlockState state, final UseOnContext context) {
        return InteractionResult.PASS;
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
