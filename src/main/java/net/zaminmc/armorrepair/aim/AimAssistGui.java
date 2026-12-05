package net.zaminmc.armorrepair.aim;

import java.io.IOException;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.ResourceLocation;

/**
 * The original aim-assist settings GUI. The layout, the widgets and the
 * behaviour are unchanged; the only differences are the moved references
 * and that Apply now PERSISTS the settings to config/armorrepair.cfg.
 */
public class AimAssistGui extends GuiScreen {
   private static final ResourceLocation BACKGROUND = new ResourceLocation("textures/gui/demo_background.png");
   private GuiTextField strengthField;
   private GuiTextField distanceField;
   private GuiTextField smoothField;
   private GuiTextField fovField;
   private GuiTextField verticalField;
   private GuiTextField horizontalField;
   private GuiButton toggleMobsButton;
   private GuiButton togglePlayersButton;
   private GuiButton toggleSmoothButton;
   private GuiButton toggleClickButton;
   private GuiButton toggleSilentButton;
   private GuiButton closeButton;
   private GuiButton applyButton;

   public void initGui() {
      super.initGui();
      int centerX = this.width / 2;
      int startY = 50;
      this.strengthField = new GuiTextField(0, this.fontRendererObj, centerX - 50, startY + 20, 100, 20);
      this.strengthField.setText(String.valueOf(AimHelper.config.strength));
      this.strengthField.setMaxStringLength(10);
      this.distanceField = new GuiTextField(1, this.fontRendererObj, centerX - 50, startY + 50, 100, 20);
      this.distanceField.setText(String.valueOf(AimHelper.config.maxDistance));
      this.distanceField.setMaxStringLength(10);
      this.smoothField = new GuiTextField(2, this.fontRendererObj, centerX - 50, startY + 80, 100, 20);
      this.smoothField.setText(String.valueOf(AimHelper.config.smoothFactor));
      this.smoothField.setMaxStringLength(10);
      this.fovField = new GuiTextField(3, this.fontRendererObj, centerX - 50, startY + 110, 100, 20);
      this.fovField.setText(String.valueOf(AimHelper.config.fov));
      this.fovField.setMaxStringLength(10);
      this.verticalField = new GuiTextField(4, this.fontRendererObj, centerX - 50, startY + 140, 100, 20);
      this.verticalField.setText(String.valueOf(AimHelper.config.verticalStrength));
      this.verticalField.setMaxStringLength(10);
      this.horizontalField = new GuiTextField(5, this.fontRendererObj, centerX - 50, startY + 170, 100, 20);
      this.horizontalField.setText(String.valueOf(AimHelper.config.horizontalStrength));
      this.horizontalField.setMaxStringLength(10);
      this.toggleMobsButton = new GuiButton(10, centerX - 100, startY + 210, 95, 20, "Mobs: " + (AimHelper.config.onlyMobs ? "ON" : "OFF"));
      this.togglePlayersButton = new GuiButton(11, centerX + 5, startY + 210, 95, 20, "Players: " + (AimHelper.config.onlyPlayers ? "ON" : "OFF"));
      this.toggleSmoothButton = new GuiButton(12, centerX - 100, startY + 240, 95, 20, "Smooth: " + (AimHelper.config.smoothAim ? "ON" : "OFF"));
      this.toggleClickButton = new GuiButton(13, centerX + 5, startY + 240, 95, 20, "Require Click: " + (AimHelper.config.requireClick ? "ON" : "OFF"));
      this.toggleSilentButton = new GuiButton(14, centerX - 100, startY + 270, 95, 20, "Silent: " + (AimHelper.config.silent ? "ON" : "OFF"));
      this.applyButton = new GuiButton(15, centerX - 100, startY + 310, 95, 20, "Apply Settings");
      this.closeButton = new GuiButton(16, centerX + 5, startY + 310, 95, 20, "Close");
      this.buttonList.add(this.toggleMobsButton);
      this.buttonList.add(this.togglePlayersButton);
      this.buttonList.add(this.toggleSmoothButton);
      this.buttonList.add(this.toggleClickButton);
      this.buttonList.add(this.toggleSilentButton);
      this.buttonList.add(this.applyButton);
      this.buttonList.add(this.closeButton);
   }

   public void drawScreen(int mouseX, int mouseY, float partialTicks) {
      this.drawGradientRect(0, 0, this.width, this.height, Integer.MIN_VALUE, Integer.MIN_VALUE);
      int centerX = this.width / 2;
      int startY = 50;
      GlStateManager.pushMatrix();
      GlStateManager.scale(2.0F, 2.0F, 2.0F);
      this.drawCenteredString(this.fontRendererObj, EnumChatFormatting.GOLD + "MOG-AIMASSIST", centerX / 2, 15, 16777215);
      GlStateManager.popMatrix();
      this.drawCenteredString(this.fontRendererObj, EnumChatFormatting.WHITE + "Aim Assist Configuration", centerX, startY - 10, 16777215);
      String statusText = AimHelper.aimAssistEnabled ? EnumChatFormatting.GREEN + "ENABLED" : EnumChatFormatting.RED + "DISABLED";
      this.drawCenteredString(this.fontRendererObj, "Status: " + statusText, centerX, startY + 5, 16777215);
      this.drawString(this.fontRendererObj, EnumChatFormatting.YELLOW + "Strength (0.0-1.0):", centerX - 100, startY + 25, 16777215);
      this.drawString(this.fontRendererObj, EnumChatFormatting.YELLOW + "Max Distance (1.0-10.0):", centerX - 100, startY + 55, 16777215);
      this.drawString(this.fontRendererObj, EnumChatFormatting.YELLOW + "Smooth Factor (0.1-1.0):", centerX - 100, startY + 85, 16777215);
      this.drawString(this.fontRendererObj, EnumChatFormatting.YELLOW + "FOV (30-180):", centerX - 100, startY + 115, 16777215);
      this.drawString(this.fontRendererObj, EnumChatFormatting.YELLOW + "Vertical Strength (0.0-2.0):", centerX - 100, startY + 145, 16777215);
      this.drawString(this.fontRendererObj, EnumChatFormatting.YELLOW + "Horizontal Strength (0.0-2.0):", centerX - 100, startY + 175, 16777215);
      this.drawString(this.fontRendererObj, EnumChatFormatting.GRAY + "Press G to toggle aim assist", centerX - 100, startY + 350, 16777215);
      this.drawString(this.fontRendererObj, EnumChatFormatting.GRAY + "Press H to open this GUI", centerX - 100, startY + 365, 16777215);
      this.drawString(this.fontRendererObj, EnumChatFormatting.GRAY + "Ignore players with /aimhelper add <name>", centerX - 100, startY + 380, 16777215);
      this.strengthField.drawTextBox();
      this.distanceField.drawTextBox();
      this.smoothField.drawTextBox();
      this.fovField.drawTextBox();
      this.verticalField.drawTextBox();
      this.horizontalField.drawTextBox();
      super.drawScreen(mouseX, mouseY, partialTicks);
   }

   protected void actionPerformed(GuiButton button) throws IOException {
      switch (button.id) {
         case 10:
            AimHelper.config.onlyMobs = !AimHelper.config.onlyMobs;
            this.toggleMobsButton.displayString = "Mobs: " + (AimHelper.config.onlyMobs ? "ON" : "OFF");
            break;
         case 11:
            AimHelper.config.onlyPlayers = !AimHelper.config.onlyPlayers;
            this.togglePlayersButton.displayString = "Players: " + (AimHelper.config.onlyPlayers ? "ON" : "OFF");
            break;
         case 12:
            AimHelper.config.smoothAim = !AimHelper.config.smoothAim;
            this.toggleSmoothButton.displayString = "Smooth: " + (AimHelper.config.smoothAim ? "ON" : "OFF");
            break;
         case 13:
            AimHelper.config.requireClick = !AimHelper.config.requireClick;
            this.toggleClickButton.displayString = "Require Click: " + (AimHelper.config.requireClick ? "ON" : "OFF");
            break;
         case 14:
            AimHelper.config.silent = !AimHelper.config.silent;
            this.toggleSilentButton.displayString = "Silent: " + (AimHelper.config.silent ? "ON" : "OFF");
            break;
         case 15:
            this.applySettings();
            this.mc.thePlayer.addChatMessage(new ChatComponentText(
                    EnumChatFormatting.GREEN + "[MOG-AIMASSIST] Settings applied!"));
            break;
         case 16:
            this.mc.displayGuiScreen(null);
      }
   }

   private void applySettings() {
      try {
         AimHelper.config.strength = Float.parseFloat(this.strengthField.getText());
         AimHelper.config.maxDistance = Float.parseFloat(this.distanceField.getText());
         AimHelper.config.smoothFactor = Float.parseFloat(this.smoothField.getText());
         AimHelper.config.fov = Float.parseFloat(this.fovField.getText());
         AimHelper.config.verticalStrength = Float.parseFloat(this.verticalField.getText());
         AimHelper.config.horizontalStrength = Float.parseFloat(this.horizontalField.getText());
      } catch (NumberFormatException e) {
         this.mc.thePlayer.addChatMessage(new ChatComponentText(
                 EnumChatFormatting.RED + "[MOG-AIMASSIST] Invalid number format!"));
         return;
      }
      // v4.4.0: persistence - the applied settings survive the restart
      AimHelper.config.save(net.zaminmc.armorrepair.ArmorRepairConfig.getConfigFile());
   }

   protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws IOException {
      super.mouseClicked(mouseX, mouseY, mouseButton);
      this.strengthField.mouseClicked(mouseX, mouseY, mouseButton);
      this.distanceField.mouseClicked(mouseX, mouseY, mouseButton);
      this.smoothField.mouseClicked(mouseX, mouseY, mouseButton);
      this.fovField.mouseClicked(mouseX, mouseY, mouseButton);
      this.verticalField.mouseClicked(mouseX, mouseY, mouseButton);
      this.horizontalField.mouseClicked(mouseX, mouseY, mouseButton);
   }

   protected void keyTyped(char typedChar, int keyCode) throws IOException {
      if (keyCode == 1 || keyCode == 35) {
         this.mc.displayGuiScreen(null);
      } else if (!this.strengthField.isFocused()
         && !this.distanceField.isFocused()
         && !this.smoothField.isFocused()
         && !this.fovField.isFocused()
         && !this.verticalField.isFocused()
         && !this.horizontalField.isFocused()) {
         super.keyTyped(typedChar, keyCode);
      } else {
         this.strengthField.textboxKeyTyped(typedChar, keyCode);
         this.distanceField.textboxKeyTyped(typedChar, keyCode);
         this.smoothField.textboxKeyTyped(typedChar, keyCode);
         this.fovField.textboxKeyTyped(typedChar, keyCode);
         this.verticalField.textboxKeyTyped(typedChar, keyCode);
         this.horizontalField.textboxKeyTyped(typedChar, keyCode);
      }
   }

   public void updateScreen() {
      super.updateScreen();
      this.strengthField.updateCursorCounter();
      this.distanceField.updateCursorCounter();
      this.smoothField.updateCursorCounter();
      this.fovField.updateCursorCounter();
      this.verticalField.updateCursorCounter();
      this.horizontalField.updateCursorCounter();
   }

   public boolean doesGuiPauseGame() {
      return false;
   }
}
