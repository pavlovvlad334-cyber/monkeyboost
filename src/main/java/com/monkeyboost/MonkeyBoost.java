package com.monkeyboost;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;

@Mod(MonkeyBoost.MODID)
public class MonkeyBoost {
    public static final String MODID = "monkeyboost";

    public MonkeyBoost(IEventBus modEventBus) {
        NeoForge.EVENT_BUS.addListener(MonkeyBrain::onEntityTick);
        NeoForge.EVENT_BUS.addListener(MonkeyBrain::onDrops);
    }
}
