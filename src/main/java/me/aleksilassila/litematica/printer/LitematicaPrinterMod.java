package me.aleksilassila.litematica.printer;

import fi.dy.masa.malilib.event.InitializationHandler;
import me.aleksilassila.litematica.printer.testing.PrinterCiTestHarness;
import me.aleksilassila.litematica.printer.testing.BrushMachineCiTestHarness;
import me.aleksilassila.litematica.printer.testing.SchematicCorpusCiHarness;
import me.aleksilassila.litematica.printer.utils.RemoteContainerUtils;
import net.fabricmc.api.ClientModInitializer;

public class LitematicaPrinterMod implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        RemoteContainerUtils.init();
        InitializationHandler.getInstance().registerInitializationHandler(new InitHandler());
        SchematicCorpusCiHarness.init();
        PrinterCiTestHarness.init();
        BrushMachineCiTestHarness.init();
    }
}
