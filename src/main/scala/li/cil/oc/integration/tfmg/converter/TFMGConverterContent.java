package li.cil.oc.integration.tfmg.converter;

import li.cil.oc.OpenComputers;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.material.MapColor;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

/**
 * Registers the TFMG electricity to Forge Energy converter.
 *
 * The block entity extends TFMG classes, so this class must only be touched when TFMG is
 * loaded. Callers guard every access with a mod-loaded check.
 */
public final class TFMGConverterContent {
    public static final String NAME = "tfmg_converter";

    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(OpenComputers.ID());
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(OpenComputers.ID());
    private static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITIES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, OpenComputers.ID());

    public static final DeferredBlock<TFMGConverterBlock> BLOCK = BLOCKS.register(NAME,
            () -> new TFMGConverterBlock(Block.Properties.of()
                    .mapColor(MapColor.METAL)
                    .strength(2.0F, 6.0F)
                    .sound(SoundType.NETHERITE_BLOCK)
                    .noOcclusion()));

    public static final DeferredItem<BlockItem> ITEM = ITEMS.register(NAME,
            () -> new BlockItem(BLOCK.get(), new Item.Properties()));

    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<TFMGConverterBlockEntity>> BLOCK_ENTITY =
            BLOCK_ENTITIES.register(NAME,
                    () -> BlockEntityType.Builder.of(TFMGConverterBlockEntity::new, BLOCK.get()).build(null));

    private TFMGConverterContent() {
    }

    public static void init(final IEventBus modBus) {
        BLOCKS.register(modBus);
        ITEMS.register(modBus);
        BLOCK_ENTITIES.register(modBus);
        modBus.addListener(TFMGConverterContent::registerCapabilities);
    }

    private static void registerCapabilities(final RegisterCapabilitiesEvent event) {
        event.registerBlockEntity(Capabilities.EnergyStorage.BLOCK, BLOCK_ENTITY.get(),
                TFMGConverterBlockEntity::getEnergyCapability);
    }

    public static void addCreativeItems(final BuildCreativeModeTabContentsEvent event) {
        event.accept(ITEM.get());
    }
}
