package mindustry.game;

import mindustry.annotations.Annotations.*;

import arc.Events;
import arc.struct.IntMap;
import arc.struct.ObjectMap;
import arc.struct.ObjectMap.Entries;
import arc.struct.ObjectMap.Entry;
import arc.util.Log;
import arc.util.Time;
import mindustry.Vars;
import mindustry.game.EventType.LaunchItemEvent;
import mindustry.game.EventType.PlayerJoin;
import mindustry.game.EventType.SectorLaunchEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.SectorInfo.ExportStat;
import mindustry.gen.Call;
import mindustry.type.Item;
import mindustry.type.ItemSeq;
import mindustry.type.ItemStack;
import mindustry.type.Planet;
import mindustry.type.Sector;
import mindustry.world.modules.ItemModule;

public class SectorSim {
   static final float sampleInterval = 15.0F;
   static final float simInterval = 5.0F;
   static ObjectMap<String, float[]> rates = new ObjectMap();
   static int[] lastSample;
   static float sampleTimer;
   static float simTimer;
   static ObjectMap<String, float[]> exportAcc = new ObjectMap();
   public static ObjectMap<String, IntMap<Integer>> stockpiles = new ObjectMap();
   public static ObjectMap<String, String> exportDest = new ObjectMap();
   public static ObjectMap<String, IntMap<Float>> exportRates = new ObjectMap();

   public static void init() {
      Events.on(WorldLoadEvent.class, e -> {
         if (Vars.net.server() && Vars.state.isCampaign()) {
            resetSampler();
         }
      });
      Events.on(SectorLaunchEvent.class, e -> {
         if (Vars.net.server() && Vars.state.isCampaign()) {
            sample();
            resetSampler();
         }
      });
      Events.on(PlayerJoin.class, e -> {
         if (Vars.net.server() && Vars.state.isCampaign()) {
            syncStockpiles();
         }
      });
      Events.run(Trigger.update, () -> {
         if (Vars.net.server() && Vars.state.isCampaign() && Vars.state.getSector() != null) {
            sampleTimer = sampleTimer + Time.delta;
            if (sampleTimer >= 15.0F) {
               sampleTimer = 0.0F;
               sample();
            }

            simTimer = simTimer + Time.delta;
            if (simTimer >= 5.0F) {
               tickAway(5.0F);
               simTimer = 0.0F;
               syncStockpiles();
            }
         }
      });
   }

   static void resetSampler() {
      sampleTimer = 0.0F;
      lastSample = null;
      sample();
   }

   public static void onSectorUnloaded(Sector sector) {
      sample();
      syncStockpiles();
   }

   static void sample() {
      Sector sector = Vars.state.getSector();
      if (sector != null && Vars.state.isGame() && Vars.state.isCampaign()) {
         if (Vars.state.rules.defaultTeam.core() != null) {
            ItemModule items = Vars.state.rules.defaultTeam.items();
            int n = Vars.content.items().size;
            int[] cur = new int[n];

            for (int i = 0; i < n; i++) {
               cur[i] = items.get(Vars.content.item(i));
            }

            if (lastSample != null) {
               float[] rate = (float[])rates.get(mindustry.game.PartySystem.sectorName(sector), () -> new float[n]);

               for (int i = 0; i < n; i++) {
                  float delta = Math.max((float)(cur[i] - lastSample[i]), 0.0F);
                  rate[i] = delta / 15.0F;
               }
            }

            lastSample = cur;
         }
      }
   }

   static void tickAway(float dt) {
      int n = Vars.content.items().size;

      for (Planet planet : Vars.content.planets()) {
         for (Sector sector : planet.sectors) {
            if (sector.hasBase() && !sector.isFrozen() && !sector.isBeingPlayed()) {
               String name = mindustry.game.PartySystem.sectorName(sector);
               float[] rate = (float[])rates.get(name);
               if (rate != null) {
                  ItemSeq add = new ItemSeq();
                  int total = 0;

                  for (int i = 0; i < n; i++) {
                     int amount = (int)(rate[i] * dt);
                     if (amount > 0) {
                        add.add(Vars.content.item(i), amount);
                        total += amount;
                     }
                  }

                  if (total > 0) {
                     sector.addItems(add);
                  }
               }

               simulateExports(sector, dt);
            }
         }
      }
   }

   static void simulateExports(Sector sector, float dt) {
      Sector dest = sector.info.destination;
      if (dest != null && dest != sector && dest.hasBase()) {
         if (sector.info.export.size != 0) {
            String name = mindustry.game.PartySystem.sectorName(sector);
            float[] acc = (float[])exportAcc.get(name, () -> new float[Vars.content.items().size]);

            for (Item item : Vars.content.items()) {
               ExportStat stat = (ExportStat)sector.info.export.get(item);
               if (stat != null && !(stat.mean <= 0.0F)) {
                  acc[item.id] = acc[item.id] + stat.mean * dt;
                  int available = Math.max(sector.info.items.get(item), 0);
                  int move = Math.min((int)acc[item.id], available);
                  if (move > 0) {
                     acc[item.id] = acc[item.id] - move;
                     sector.removeItem(item, move);
                     sector.info.handleItemExport(item, move);
                     if (dest.isBeingPlayed()) {
                        dest.info.handleItemImport(item, move);
                        Events.fire(new LaunchItemEvent(new ItemStack(item, move)));
                     } else {
                        ItemSeq seq = new ItemSeq();
                        seq.add(item, move);
                        dest.addItems(seq);
                        dest.info.handleItemImport(item, move);
                     }
                  }
               }
            }
         }
      }
   }

   public static float rateOf(Sector sector, Item item) {
      float[] rate = (float[])rates.get(mindustry.game.PartySystem.sectorName(sector));
      return rate != null && item.id < rate.length ? rate[item.id] : 0.0F;
   }

   static void syncStockpiles() {
      StringBuilder str = new StringBuilder();
      int count = 0;

      for (Planet planet : Vars.content.planets()) {
         for (Sector sector : planet.sectors) {
            if (sector.hasBase() && !sector.isBeingPlayed()) {
               StringBuilder body = new StringBuilder();

               for (ItemStack stack : sector.info.items) {
                  if (stack.amount > 0) {
                     body.append(body.length() == 0 ? "" : ",").append(stack.item.id).append(":").append(stack.amount);
                  }
               }

               StringBuilder exp = new StringBuilder();
               if (sector.info.destination != null && sector.info.destination != sector && sector.info.destination.hasBase()) {
                  exp.append("#").append(mindustry.game.PartySystem.sectorName(sector.info.destination));
                  Entries var12 = sector.info.export.entries().iterator();

                  while (var12.hasNext()) {
                     Entry<Item, ExportStat> e = (Entry<Item, ExportStat>)var12.next();
                     if (((ExportStat)e.value).mean > 0.0F) {
                        exp.append("#").append(((Item)e.key).id).append(":").append((int)(((ExportStat)e.value).mean * 100.0F) / 100.0F);
                     }
                  }
               }

               if (body.length() != 0 || exp.length() != 0) {
                  str.append(count == 0 ? "" : "|")
                     .append(mindustry.game.PartySystem.sectorName(sector))
                     .append(";")
                     .append((CharSequence)body)
                     .append((CharSequence)exp);
                  count++;
               }
            }
         }
      }

      if (count > 0 || Vars.net.server()) {
         String data = count + (count > 0 ? "|" + str : "");
         mindustry.game.MultiWorld.withGlobalBroadcast(() -> Call.syncSectorStockpiles(data));
      }
   }

   @Remote(targets = Loc.server)
      public static void syncSectorStockpiles(String data) {
      if (Vars.net.client() && data != null) {
         stockpiles.clear();
         exportDest.clear();
         exportRates.clear();

         try {
            if (data.isEmpty()) {
               return;
            }

            String[] toks = data.split("\\|");
            int count = Integer.parseInt(toks[0]);

            for (int i = 1; i <= count && i < toks.length; i++) {
               String[] kv = toks[i].split(";", 2);
               if (kv.length >= 2) {
                  String sec = kv[0];
                  String[] blocks = kv[1].split("#");
                  IntMap<Integer> map = new IntMap();
                  if (!blocks[0].isEmpty()) {
                     for (String pair : blocks[0].split(",")) {
                        String[] ia = pair.split(":");
                        if (ia.length >= 2) {
                           map.put(Integer.parseInt(ia[0]), Integer.parseInt(ia[1]));
                        }
                     }
                  }

                  stockpiles.put(sec, map);
                  if (blocks.length > 1 && !blocks[1].isEmpty()) {
                     exportDest.put(sec, blocks[1]);
                     if (blocks.length > 2) {
                        IntMap<Float> rt = new IntMap();

                        for (String pairx : blocks[2].split(",")) {
                           String[] ia = pairx.split(":");
                           if (ia.length >= 2) {
                              try {
                                 rt.put(Integer.parseInt(ia[0]), Float.parseFloat(ia[1]));
                              } catch (Exception var15) {
                              }
                           }
                        }

                        exportRates.put(sec, rt);
                     }
                  }
               }
            }
         } catch (Exception var16) {
            Log.err("Failed to parse sector stockpiles", var16);
         }
      }
   }
}
