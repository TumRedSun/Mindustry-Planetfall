package mindustry.game;

import mindustry.annotations.Annotations.*;

import arc.Core;
import arc.Events;
import arc.struct.IntSeq;
import arc.struct.ObjectMap;
import arc.struct.ObjectMap.Entries;
import arc.struct.ObjectMap.Entry;
import arc.struct.ObjectMap.Values;
import arc.util.Log;
import arc.util.Nullable;
import mindustry.Vars;
import mindustry.ctype.ContentType;
import mindustry.game.EventType.PartyUpdateEvent;
import mindustry.game.EventType.PlayerJoin;
import mindustry.game.EventType.PlayerLeave;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.type.Planet;
import mindustry.type.Sector;

public class PartySystem {
   public static ObjectMap<String, mindustry.game.PartySystem.Party> parties = new ObjectMap();
   public static ObjectMap<Integer, String> playerSectors = new ObjectMap();
   public static int nextId = 1;

   public static void init() {
      Events.on(PlayerJoin.class, e -> {
         if (Vars.net.server()) {
            sync();
         }
      });
      Events.on(PlayerLeave.class, e -> {
         if (Vars.net.server()) {
            if (removeMemberInternal(e.player.id)) {
               sync();
            }
         }
      });
      Events.on(WorldLoadEvent.class, e -> {
         if (Vars.net.server() && mindustry.game.MultiWorld.activeInstance() != null) {
            mindustry.game.MultiWorld.Instance inst = mindustry.game.MultiWorld.activeInstance();
            if (inst.sector != null) {
               for (Player p : inst.players) {
                  playerSectors.put(p.id, sectorName(inst.sector));
               }

               sync();
            }
         }
      });
   }

   @Nullable
   public static mindustry.game.PartySystem.Party partyOf(int playerId) {
      Values var1 = parties.values().iterator();

      while (var1.hasNext()) {
         mindustry.game.PartySystem.Party p = (mindustry.game.PartySystem.Party)var1.next();
         if (p.members.contains(playerId)) {
            return p;
         }
      }

      return null;
   }

   public static boolean isMaster(int playerId) {
      mindustry.game.PartySystem.Party p = partyOf(playerId);
      return p != null && p.master == playerId;
   }

   public static boolean isInvisible(int playerId) {
      mindustry.game.PartySystem.Party p = partyOf(playerId);
      return p != null && p.invisible.contains(playerId);
   }

   public static String sectorName(Sector sector) {
      return sector.planet.name + ":" + sector.id;
   }

   @Nullable
   public static Sector sectorFromName(String name) {
      int idx = name.indexOf(58);
      if (idx < 0) {
         return null;
      } else {
         Planet planet = (Planet)Vars.content.getByName(ContentType.planet, name.substring(0, idx));
         if (planet == null) {
            return null;
         } else {
            try {
               return (Sector)planet.sectors.get(Integer.parseInt(name.substring(idx + 1)));
            } catch (NumberFormatException var4) {
               return null;
            }
         }
      }
   }

   static boolean removeMemberInternal(int playerId) {
      mindustry.game.PartySystem.Party p = partyOf(playerId);
      if (p == null) {
         return false;
      } else {
         p.members.removeValue(playerId);
         p.invisible.removeValue(playerId);
         boolean wasMaster = p.master == playerId;
         if (wasMaster || p.members.size == 0) {
            for (int i = 0; i < p.members.size; i++) {
               Player m = (Player)Groups.player.getByID(p.members.get(i));
               if (m != null && wasMaster) {
                  m.sendMessage(Core.bundle.get("party.disbanded"));
               }
            }

            parties.remove(p.id);
         } else if (p.master == -1) {
            parties.remove(p.id);
         }

         return true;
      }
   }

   static String snapshot() {
      StringBuilder str = new StringBuilder();
      str.append(parties.size);
      Values var1 = parties.values().iterator();

      while (var1.hasNext()) {
         mindustry.game.PartySystem.Party p = (mindustry.game.PartySystem.Party)var1.next();
         str.append('|').append(p.id).append(';').append(p.master).append(';');

         for (int i = 0; i < p.members.size; i++) {
            str.append(p.members.get(i));
            if (i < p.members.size - 1) {
               str.append(',');
            }
         }

         str.append('!');

         for (int ix = 0; ix < p.invisible.size; ix++) {
            str.append(p.invisible.get(ix));
            if (ix < p.invisible.size - 1) {
               str.append(',');
            }
         }
      }

      str.append('#').append(playerSectors.size);
      Entries var4 = playerSectors.entries().iterator();

      while (var4.hasNext()) {
         Entry<Integer, String> e = (Entry<Integer, String>)var4.next();
         str.append('|').append(e.key).append(';').append((String)e.value);
      }

      return str.toString();
   }

   static void parse(String data) {
      parties.clear();
      playerSectors.clear();
      parseMerge(data);
   }

   static void parseMerge(String data) {
      try {
         String[] parts = data.split("#", 2);
         String partyPart = parts[0];
         if (parts.length > 1 && !parts[1].isEmpty()) {
            String[] toks = parts[1].split("\\|");

            for (int i = 1; i < toks.length; i++) {
               if (!toks[i].isEmpty()) {
                  String[] kv = toks[i].split(";", 2);
                  if (kv.length >= 2) {
                     playerSectors.put(Integer.parseInt(kv[0]), kv[1]);
                  }
               }
            }
         }

         if (partyPart.isEmpty()) {
            return;
         }

         String[] top = partyPart.split("\\|", 2);
         int count = Integer.parseInt(top[0]);
         String body = top.length > 1 ? top[1] : "";
         if (count == 0) {
            return;
         }

         String[] entries = body.split("\\|");

         for (int ix = 0; ix < count && ix < entries.length; ix++) {
            String[] sections = entries[ix].split("!", 2);
            String[] header = sections[0].split(";");
            mindustry.game.PartySystem.Party p = new mindustry.game.PartySystem.Party();
            p.id = header[0];
            p.master = Integer.parseInt(header[1]);
            if (header.length > 2 && !header[2].isEmpty()) {
               for (String s : header[2].split(",")) {
                  p.members.add(Integer.parseInt(s));
               }
            }

            if (sections.length > 1 && !sections[1].isEmpty()) {
               for (String s : sections[1].split(",")) {
                  p.invisible.add(Integer.parseInt(s));
               }
            }

            parties.put(p.id, p);
         }
      } catch (Exception var15) {
         Log.err("Failed to parse party snapshot", var15);
      }
   }

   static void sync() {
      Events.fire(new PartyUpdateEvent());
      if (Vars.net.server()) {
         mindustry.game.MultiWorld.withGlobalBroadcast(() -> Call.syncParties(snapshot()));
         SpaceInfo.buildPlanetData();
      }
   }

   @Remote(targets = Loc.client)
      public static void createParty(Player player) {
      if (Vars.net.server() && player != null) {
         removeMemberInternal(player.id);
         mindustry.game.PartySystem.Party p = new mindustry.game.PartySystem.Party();
         p.id = nextId++ + "";
         p.master = player.id;
         p.members.add(player.id);
         parties.put(p.id, p);
         sync();
         player.sendMessage(Core.bundle.get("party.created"));
      }
   }

   @Remote(targets = Loc.client)
      public static void joinParty(Player player, String partyId) {
      if (Vars.net.server() && player != null && partyId != null) {
         mindustry.game.PartySystem.Party p = (mindustry.game.PartySystem.Party)parties.get(partyId);
         if (p != null && !p.members.contains(player.id)) {
            removeMemberInternal(player.id);
            p.members.add(player.id);
            sync();
            player.sendMessage(Core.bundle.get("party.joined"));
         }
      }
   }

   @Remote(targets = Loc.client)
      public static void leaveParty(Player player) {
      if (Vars.net.server() && player != null) {
         if (removeMemberInternal(player.id)) {
            sync();
            player.sendMessage(Core.bundle.get("party.left"));
         }
      }
   }

   @Remote(targets = Loc.client)
      public static void setPartyInvisible(Player player, boolean on) {
      if (Vars.net.server() && player != null) {
         mindustry.game.PartySystem.Party p = partyOf(player.id);
         if (p != null && p.master != player.id) {
            if (on) {
               p.invisible.add(player.id);
               player.sendMessage(Core.bundle.get("party.invisible.on"));
            } else {
               p.invisible.removeValue(player.id);
               player.sendMessage(Core.bundle.get("party.invisible.off"));
            }

            sync();
         }
      }
   }

   @Remote(targets = Loc.client)
      public static void partyLaunch(Player player, String sectorNameStr) {
      if (Vars.net.server() && player != null && sectorNameStr != null) {
         Sector sector = sectorFromName(sectorNameStr);
         if (sector != null) {
            mindustry.game.PartySystem.Party p = partyOf(player.id);
            if (p != null && p.master == player.id) {
               applyLaunch(player, sector, null);
            }
         }
      }
   }

   static void applyLaunch(Player player, Sector sector, @Nullable String targetAddr) {
      playerSectors.put(player.id, sectorName(sector));
      sync();
   }

   @Remote(targets = Loc.client)
   public static void requestSectorLaunch(Player player, String sectorNameStr) {
      requestSectorLaunchServer(player, sectorNameStr);
   }

   public static void requestSectorLaunchServer(Player player, String sectorNameStr) {
      if (Vars.net.server() && player != null && sectorNameStr != null) {
         Sector sector = sectorFromName(sectorNameStr);
         if (sector == null) {
            Log.warn("ultiworld] @ requested unknown sector @", player.plainName(), sectorNameStr);
            return;
         }

         Log.info("ultiworld] sector launch request from @ for @", player.plainName(), sector.name());
         if (sector.preset != null && sector.preset.requireUnlock && sector.preset.locked() && !sector.hasBase() && sector.preset.techNode != null) {
            Log.info("ultiworld] launch denied for @: sector is locked", player.plainName());
            player.sendMessage(Core.bundle.get("party.launch.deny"));
            return;
         }

         mindustry.game.MultiWorld.Instance cur = mindustry.game.MultiWorld.instanceOf(player);
         if (cur != null && cur.sector == sector) {
            player.sendMessage(Core.bundle.get("party.launch.here"));
         } else {
            Core.app.post(() -> mindustry.game.MultiWorld.movePlayerToSector(player, sector));
         }
      }
   }

   public static void playWorldHeadless(Sector sector) {
      mindustry.game.MultiWorld.getOrLoad(sector);
   }

   static void remapPlayer(int oldId, int newId) {
      Values sec = parties.values().iterator();

      while (sec.hasNext()) {
         mindustry.game.PartySystem.Party p = (mindustry.game.PartySystem.Party)sec.next();
         int idx = p.members.indexOf(oldId);
         if (idx >= 0) {
            p.members.set(idx, newId);
         }

         if (p.master == oldId) {
            p.master = newId;
         }

         int iidx = p.invisible.indexOf(oldId);
         if (iidx >= 0) {
            p.invisible.set(iidx, newId);
         }
      }

      String secx = (String)playerSectors.get(oldId, (String)null);
      if (secx != null) {
         playerSectors.remove(oldId);
         playerSectors.put(newId, secx);
      }

      sync();
   }

   @Remote(targets = Loc.server)
      public static void syncParties(String data) {
      if (Vars.net.client() && data != null) {
         parse(data);
         Events.fire(new PartyUpdateEvent());
      }
   }

   public static class Party {
      public String id = "";
      public int master = -1;
      public IntSeq members = new IntSeq();
      public IntSeq invisible = new IntSeq();
   }
}
