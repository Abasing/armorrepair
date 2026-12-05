package net.zaminmc.armorrepair.aim;

import java.util.ArrayList;
import java.util.List;

import net.minecraftforge.common.config.Configuration;

/**
 * The AimHelper settings - the original standalone aim-assist config object,
 * unchanged field by field, now persisted to config/armorrepair.cfg
 * (category "aimhelper") and extended with the player ignore list
 * (v4.4.0): /aimhelper add|remove <player-name>.
 */
public class AimAssistConfig {
   public float strength = 0.5F;
   public float maxDistance = 4.0F;
   public boolean onlyMobs = true;
   public boolean onlyPlayers = false;
   public boolean smoothAim = true;
   public float smoothFactor = 0.3F;
   public boolean requireClick = false;
   public float fov = 90.0F;
   public boolean silent = false;
   public float verticalStrength = 0.8F;
   public float horizontalStrength = 1.0F;

   /** v4.4.0: player names the assist never targets (case-insensitive). */
   public final List<String> ignoredPlayers = new ArrayList<String>();

   /** True when the given player name is on the ignore list. */
   public boolean isIgnored(String playerName) {
      if (playerName == null) return false;
      for (String n : ignoredPlayers) {
         if (n.equalsIgnoreCase(playerName)) return true;
      }
      return false;
   }

   /** Adds a name (deduplicated case-insensitively). True when added. */
   public boolean addIgnored(String name) {
      if (name == null || name.trim().isEmpty()) return false;
      if (isIgnored(name.trim())) return false;
      ignoredPlayers.add(name.trim());
      return true;
   }

   /** Removes a name (case-insensitive). True when it was on the list. */
   public boolean removeIgnored(String name) {
      if (name == null) return false;
      for (String n : ignoredPlayers) {
         if (n.equalsIgnoreCase(name.trim())) {
            ignoredPlayers.remove(n);
            return true;
         }
      }
      return false;
   }

   /** Reads the "aimhelper" category of config/armorrepair.cfg. */
   public void load(Configuration c) {
      strength = c.getFloat("strength", "aimhelper", strength, 0.0F, 1.0F,
              "How much of the aim correction is applied per tick (0.0-1.0).");
      maxDistance = c.getFloat("maxDistance", "aimhelper", maxDistance, 1.0F, 64.0F,
              "Targets further away than this (blocks) are ignored.");
      onlyMobs = c.getBoolean("onlyMobs", "aimhelper", onlyMobs,
              "Target mobs.");
      onlyPlayers = c.getBoolean("onlyPlayers", "aimhelper", onlyPlayers,
              "Target players.");
      smoothAim = c.getBoolean("smoothAim", "aimhelper", smoothAim,
              "Scale the aim correction down for a smooth turn.");
      smoothFactor = c.getFloat("smoothFactor", "aimhelper", smoothFactor, 0.05F, 1.0F,
              "The smooth-aim scale (0.05-1.0; lower = smoother).");
      requireClick = c.getBoolean("requireClick", "aimhelper", requireClick,
              "Only aim while the attack key is held.");
      fov = c.getFloat("fov", "aimhelper", fov, 10.0F, 360.0F,
              "The targeting cone in degrees.");
      silent = c.getBoolean("silent", "aimhelper", silent,
              "Move the camera relatively instead of setting the rotation.");
      verticalStrength = c.getFloat("verticalStrength", "aimhelper", verticalStrength,
              0.0F, 2.0F, "Vertical aim correction multiplier.");
      horizontalStrength = c.getFloat("horizontalStrength", "aimhelper", horizontalStrength,
              0.0F, 2.0F, "Horizontal aim correction multiplier.");
      ignoredPlayers.clear();
      for (String n : c.getStringList("ignoredPlayers", "aimhelper", new String[0],
              "Players the assist never targets (/aimhelper add|remove <name>).")) {
         if (!n.trim().isEmpty()) ignoredPlayers.add(n.trim());
      }
      if (c.hasChanged()) c.save();
   }

   /** Writes every setting (and the ignore list) back to the config file. */
   public void save(Configuration c) {
      c.get("aimhelper", "strength", strength).set(strength);
      c.get("aimhelper", "maxDistance", maxDistance).set(maxDistance);
      c.get("aimhelper", "onlyMobs", onlyMobs).set(onlyMobs);
      c.get("aimhelper", "onlyPlayers", onlyPlayers).set(onlyPlayers);
      c.get("aimhelper", "smoothAim", smoothAim).set(smoothAim);
      c.get("aimhelper", "smoothFactor", smoothFactor).set(smoothFactor);
      c.get("aimhelper", "requireClick", requireClick).set(requireClick);
      c.get("aimhelper", "fov", fov).set(fov);
      c.get("aimhelper", "silent", silent).set(silent);
      c.get("aimhelper", "verticalStrength", verticalStrength).set(verticalStrength);
      c.get("aimhelper", "horizontalStrength", horizontalStrength).set(horizontalStrength);
      c.get("aimhelper", "ignoredPlayers", new String[0],
              "Players the assist never targets (/aimhelper add|remove <name>).")
              .set(ignoredPlayers.toArray(new String[ignoredPlayers.size()]));
      c.save();
   }
}
