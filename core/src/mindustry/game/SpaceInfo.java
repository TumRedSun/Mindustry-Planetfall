package mindustry.game;

import mindustry.annotations.Annotations.*;

import arc.Core;
import arc.Events;
import arc.struct.ObjectMap;
import mindustry.Vars;
import mindustry.game.EventType.PlayerJoin;
import mindustry.gen.Call;
import mindustry.type.Planet;

public class SpaceInfo {
   public static ObjectMap<String, mindustry.game.SpaceInfo.PlanetInfo> serverPlanets = new ObjectMap();

   public static void init() {
      Events.on(PlayerJoin.class, e -> Core.app.post(mindustry.game.SpaceInfo::sendToAll));
   }

   public static void sendToAll() {
      if (Vars.net.server()) {
         StringBuilder sb = new StringBuilder();

         for (Planet planet : Vars.content.planets()) {
            if (planet.parent != null && planet.sectors.size != 0) {
               if (sb.length() > 0) {
                  sb.append(";");
               }

               sb.append(planet.name)
                  .append("|")
                  .append(planet.localizedName)
                  .append("|")
                  .append(planet.iconColor.toString())
                  .append("|")
                  .append(planet.sectors.size);
            }
         }

         Call.syncSpaceInfo(sb.toString());
      }
   }

   @Remote(targets = Loc.server)
      public static void syncSpaceInfo(String data) {
      if (Vars.net.client() && data != null) {
         serverPlanets.clear();

         for (String entry : data.split(";")) {
            String[] parts = entry.split("\\|");
            if (parts.length >= 4) {
               mindustry.game.SpaceInfo.PlanetInfo info = new mindustry.game.SpaceInfo.PlanetInfo();
               info.name = parts[0];
               info.localized = parts[1];
               info.color = parts[2];

               try {
                  info.sectors = Integer.parseInt(parts[3]);
               } catch (Throwable var8) {
                  info.sectors = 0;
               }

               serverPlanets.put(info.name, info);
            }
         }

         Events.fire(new mindustry.game.SpaceInfo.SpaceInfoEvent());
      }
   }

   public static class PlanetInfo {
      public String name;
      public String localized;
      public String color;
      public int sectors;
   }

   public static class SpaceInfoEvent {
   }
}
