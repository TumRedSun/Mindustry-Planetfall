package mindustry.game;

import mindustry.annotations.Annotations.*;

import arc.Core;
import arc.Events;
import arc.files.Fi;
import arc.struct.IntSet;
import arc.struct.ObjectMap;
import arc.struct.ObjectSet;
import arc.struct.Seq;
import arc.struct.ObjectMap.Entries;
import arc.struct.ObjectMap.Entry;
import arc.struct.ObjectSet.ObjectSetIterator;
import arc.util.Log;
import arc.util.Nullable;
import arc.util.Strings;
import arc.util.Time;
import arc.util.Timekeeper;
import arc.util.Time.DelayRun;
import arc.util.pooling.Pools;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import mindustry.Vars;
import mindustry.ai.BlockIndexer;
import mindustry.ai.ControlPathfinder;
import mindustry.ai.Pathfinder;
import mindustry.ai.WaveSpawner;
import mindustry.core.GameState;
import mindustry.core.Logic;
import mindustry.core.World;
import mindustry.core.GameState.State;
import mindustry.ctype.ContentType;
import mindustry.entities.EntityGroup;
import mindustry.game.EventType.GameOverEvent;
import mindustry.game.EventType.PlayerJoin;
import mindustry.game.EventType.RulesLoadEvent;
import mindustry.game.EventType.SectorLaunchEvent;
import mindustry.game.EventType.ServerLoadEvent;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.io.SaveIO;
import mindustry.logic.GlobalVars;
import mindustry.net.NetConnection;
import mindustry.type.Sector;
import mindustry.type.SectorPreset;

public class MultiWorld {
   static final int maxLoadedWorlds = 4;
   static final float unloadDelay = 7200.0F;
   static final float autosaveInterval = 7200.0F;
   public static Seq<mindustry.game.MultiWorld.Instance> instances = new Seq();
   public static mindustry.game.MultiWorld.Instance active;
   static ObjectMap<NetConnection, mindustry.game.MultiWorld.Instance> conWorlds = new ObjectMap();
   static ObjectMap<Integer, mindustry.game.MultiWorld.Instance> playerWorlds = new ObjectMap();
   public static boolean globalBroadcast = false;
   static float rosterTimer = 0.0F;
   static final Field[] groupFields;
   static final Field runDelayField;
   static final Field runFinishField;
   static final Seq<DelayRun> runRemoval = new Seq();
   public static ObjectMap<Integer, String[]> clientRoster;

   static EntityGroup[] snapshotGroups() {
      EntityGroup[] arr = new EntityGroup[groupFields.length];

      try {
         for (int i = 0; i < groupFields.length; i++) {
            arr[i] = (EntityGroup)groupFields[i].get(null);
         }

         return arr;
      } catch (Throwable var2) {
         throw new RuntimeException(var2);
      }
   }

   static void restoreGroups(EntityGroup[] arr) {
      try {
         for (int i = 0; i < groupFields.length; i++) {
            groupFields[i].set(null, arr[i]);
         }
      } catch (Throwable var2) {
         throw new RuntimeException(var2);
      }
   }

   public static void init() {
      Events.on(WorldLoadEvent.class, e -> {
         if (Vars.net.server() && active != null && active.state.isCampaign() && active.sector != null) {
            markVisited(active.sector);
         }
      });
      Events.on(PlayerJoin.class, e -> {
         if (Vars.net.server()) {
            syncRoster();
         }
      });
      Events.on(GameOverEvent.class, e -> {
         if (Vars.net.server() && active != null && active.sector != null && Vars.state.isCampaign()) {
            Sector lost = active.sector;
            mindustry.game.MultiWorld.Instance inst = active;
            Core.app.post(() -> {
               if (find(lost) == inst) {
                  try {
                     sectorFile(lost).delete();
                     Log.info("[multiworld] sector @ lost: save deleted, fresh landing next time", new Object[]{inst.name()});
                  } catch (Throwable var3) {
                     Log.err("[multiworld] failed to delete save of lost sector", var3);
                  }

                  if (inst.players.isEmpty()) {
                     Log.info("[multiworld] tearing down lost sector world @", new Object[]{inst.name()});
                     destroy(inst);
                  }
               }
            });
         }
      });
      Events.on(ServerLoadEvent.class, e -> {
         if (Vars.headless) {
            Core.app.post(mindustry.game.MultiWorld::bootServer);
         }
      });
      Runtime.getRuntime().addShutdownHook(new Thread(mindustry.game.MultiWorld::saveAll, "multiworld-save"));
   }

   static Fi lastSectorFile() {
      return Vars.saveDirectory.child("multiworld-last.txt");
   }

   static void bootServer() {
      if (!Vars.state.isGame()) {
         try {
            String last = lastSectorFile().exists() ? lastSectorFile().readString().trim() : null;
            if (last == null || last.isEmpty()) {
               return;
            }

            Sector sector = mindustry.game.PartySystem.sectorFromName(last);
            if (sector == null) {
               return;
            }

            Log.info("[multiworld] restoring last visited sector @", new Object[]{last});
            getOrLoad(sector);
         } catch (Throwable var2) {
            Log.err("[multiworld] failed to restore last sector", var2);
         }
      }
   }

   public static Sector entrySector() {
      String last = lastSectorFile().exists() ? lastSectorFile().readString().trim() : null;
      if (last != null && !last.isEmpty()) {
         Sector s = mindustry.game.PartySystem.sectorFromName(last);
         if (s != null) {
            return s;
         }
      }

      SectorPreset preset = (SectorPreset)Vars.content.getByName(ContentType.sector, "groundZero");
      return preset != null ? preset.sector : null;
   }

   static ObjectSet<String> visited() {
      ObjectSet<String> out = new ObjectSet();

      try {
         Object raw = Core.settings.get("sectorworlds-visited", "");
         if (raw instanceof String s) {
            for (String part : s.split(",")) {
               if (!part.isEmpty()) {
                  out.add(part);
               }
            }
         } else if (raw != null) {
            Log.info("[multiworld] dropped legacy binary 'sectorworlds-visited' settings value");
            Core.settings.remove("sectorworlds-visited");
         }
      } catch (Throwable var7) {
         Log.err("[multiworld] failed to read visited sectors", var7);
      }

      return out;
   }

   public static void markVisited(Sector sector) {
      String name = mindustry.game.PartySystem.sectorName(sector);

      try {
         try {
            lastSectorFile().writeString(name);
         } catch (Throwable var6) {
            Log.err("[multiworld] failed to write last sector file", var6);
         }

         ObjectSet<String> vis = visited();
         if (!vis.contains(name)) {
            vis.add(name);
            StringBuilder str = new StringBuilder();
            ObjectSetIterator var4 = vis.iterator();

            while (var4.hasNext()) {
               String s = (String)var4.next();
               str.append(str.length() == 0 ? "" : ",").append(s);
            }

            Core.settings.put("sectorworlds-visited", str.toString());
         }

         Core.settings.put("sectorworlds-last", name);
         Core.settings.forceSave();
      } catch (Throwable var7) {
         Log.err("[multiworld] failed to record visited sector", var7);
      }
   }

   static void capture(mindustry.game.MultiWorld.Instance inst) {
      inst.state = Vars.state;
      inst.world = Vars.world;
      inst.spawner = Vars.spawner;
      inst.indexer = Vars.indexer;
      inst.fogControl = Vars.fogControl;
      inst.controlPath = Vars.controlPath;
      inst.pathfinder = Vars.pathfinder;
      inst.runs = Time.getRuns();
      inst.groups = snapshotGroups();
      inst.seed0 = GlobalVars.rand.seed0;
      inst.seed1 = GlobalVars.rand.seed1;
   }

   static void restore(mindustry.game.MultiWorld.Instance inst) {
      Vars.state = inst.state;
      Vars.world = inst.world;
      Vars.spawner = inst.spawner;
      Vars.indexer = inst.indexer;
      Vars.fogControl = inst.fogControl;
      Vars.controlPath = inst.controlPath;
      Vars.pathfinder = inst.pathfinder;
      Time.setRuns(inst.runs);
      GlobalVars.rand.seed0 = inst.seed0;
      GlobalVars.rand.seed1 = inst.seed1;
      restoreGroups(inst.groups);
   }

   public static void activate(mindustry.game.MultiWorld.Instance inst) {
      if (inst != null) {
         if (active != inst) {
            if (active != null) {
               capture(active);
            }

            restore(inst);
            active = inst;
         }
      }
   }

   public static void activateForConnection(NetConnection con) {
      mindustry.game.MultiWorld.Instance inst = (mindustry.game.MultiWorld.Instance)conWorlds.get(con);
      if (inst != null && inst != active) {
         activate(inst);
      }
   }

   public static synchronized mindustry.game.MultiWorld.Instance adopt() {
      if (active != null && active.sector == Vars.state.getSector() && instances.contains(active, true)) {
         return active;
      } else if (!Vars.state.isGame()) {
         return null;
      } else {
         if (active != null) {
            capture(active);
         }

         mindustry.game.MultiWorld.Instance inst = new mindustry.game.MultiWorld.Instance();
         inst.sector = Vars.state.getSector();
         inst.loaded = true;
         inst.state = Vars.state;
         inst.world = Vars.world;
         inst.spawner = Vars.spawner;
         inst.indexer = Vars.indexer;
         inst.fogControl = Vars.fogControl;
         inst.controlPath = Vars.controlPath;
         inst.pathfinder = Vars.pathfinder;
         inst.runs = Time.getRuns();
         inst.groups = snapshotGroups();
         inst.seed0 = GlobalVars.rand.seed0;
         inst.seed1 = GlobalVars.rand.seed1;

         for (Player p : Groups.player) {
            inst.players.add(p);
            if (p.con != null) {
               conWorlds.put(p.con, inst);
            }

            playerWorlds.put(p.id, inst);
         }

         instances.add(inst);
         active = inst;
         Log.info("[multiworld] adopted shared world for sector @ (@ instance(s))", new Object[]{inst.name(), instances.size});
         return inst;
      }
   }

   static mindustry.game.MultiWorld.Instance create() {
      if (active != null) {
         capture(active);
      }

      mindustry.game.MultiWorld.Instance inst = new mindustry.game.MultiWorld.Instance();
      inst.state = new GameState();
      inst.world = new World();
      inst.spawner = new WaveSpawner();
      inst.indexer = new BlockIndexer();
      inst.pathfinder = new Pathfinder();
      inst.fogControl = new FogControl();
      inst.controlPath = new ControlPathfinder();
      Groups.init();
      inst.groups = snapshotGroups();
      inst.runs = new Seq();
      Time.setRuns(inst.runs);
      inst.pathfinder.boundWorld = inst.world;
      inst.indexer.boundWorld = inst.world;
      inst.fogControl.boundWorld = inst.world;
      inst.spawner.boundWorld = inst.world;
      Vars.state = inst.state;
      Vars.world = inst.world;
      Vars.spawner = inst.spawner;
      Vars.indexer = inst.indexer;
      Vars.fogControl = inst.fogControl;
      Vars.controlPath = inst.controlPath;
      Vars.pathfinder = inst.pathfinder;
      instances.add(inst);
      active = inst;
      return inst;
   }

   public static Fi sectorFile(Sector sector) {
      return Vars.saveDirectory.child("mworld-" + sector.planet.name + "-" + sector.id + ".msav");
   }

   static Fi legacySectorFile(Sector sector) {
      return Vars.saveDirectory.child("sector-" + sector.planet.name + "-" + sector.id + ".msav");
   }

   public static synchronized mindustry.game.MultiWorld.Instance getOrLoad(Sector sector) {
      mindustry.game.MultiWorld.Instance found = find(sector);
      if (found != null) {
         return found;
      } else {
         mindustry.game.MultiWorld.Instance inst = create();
         inst.sector = sector;
         Vars.world.suppressLoadEvents = true;

         label90: {
            Object restored;
            try {
               Fi file = sectorFile(sector);

               try {
                  Fi legacy = legacySectorFile(sector);
                  if (!file.exists() && legacy.exists()) {
                     legacy.moveTo(file);
                     Log.info("[multiworld] migrated legacy sector save @ -> @", new Object[]{legacy.name(), file.name()});
                  }
               } catch (Throwable var14) {
                  Log.err("[multiworld] failed to migrate legacy sector save", var14);
               }

               boolean restoredx = false;
               if (file.exists()) {
                  try {
                     SaveIO.load(file, Vars.world.makeSectorContext(sector));
                     restoredx = true;
                     Log.info("[multiworld] restored sector world @", new Object[]{inst.name()});
                  } catch (Throwable var13) {
                     Log.err("[multiworld] failed to restore sector world @, regenerating", new Object[]{var13, inst.name()});
                     file.delete();
                  }
               }

               if (!restoredx) {
                  if (sector.preset != null) {
                     sector.preset.quietUnlock();
                  }

                  Vars.world.loadSector(sector);
                  Vars.state.rules.sector = sector;
                  sector.info.origin = sector;
                  sector.info.destination = sector;
                  sector.info.attempts++;
                  Logic.onWorldLoadCampaign();
                  Events.fire(new RulesLoadEvent(Vars.state.rules));
                  Vars.logic.play();
                  Vars.state.set(State.playing);
                  Events.fire(new SectorLaunchEvent(sector));
                  Events.fire(Trigger.newGame);
                  Log.info("[multiworld] loaded new sector world @", new Object[]{inst.name()});
               } else {
                  Vars.state.rules.sector = sector;
                  Vars.state.set(State.playing);
               }

               inst.state = Vars.state;
               inst.world = Vars.world;
               inst.seed0 = GlobalVars.rand.seed0;
               inst.seed1 = GlobalVars.rand.seed1;
               afterLoad(inst);
               inst.loaded = true;
               break label90;
            } catch (Throwable var15) {
               Log.err("[multiworld] failed to load sector @", new Object[]{var15, inst.name()});
               destroy(inst);
               restored = null;
            } finally {
               Vars.world.suppressLoadEvents = false;
            }

            return (mindustry.game.MultiWorld.Instance)restored;
         }

         try {
            markVisited(sector);
         } catch (Throwable var12) {
            Log.err("[multiworld] failed to record visited sector", var12);
         }

         return inst;
      }
   }

   static void afterLoad(mindustry.game.MultiWorld.Instance inst) {
      inst.spawner.reset();
      inst.indexer.loadWorld();
      inst.pathfinder.loadWorld();
      inst.fogControl.loadWorld();
      inst.controlPath.stop();
      inst.controlPath = new ControlPathfinder();
      Vars.controlPath = inst.controlPath;
      inst.controlPath.start();
      inst.world.onWorldLoaded();
   }

   static void destroy(mindustry.game.MultiWorld.Instance inst) {
      instances.remove(inst);
      if (active == inst) {
         active = null;
         mindustry.game.MultiWorld.Instance next = instances.size > 0 ? (mindustry.game.MultiWorld.Instance)instances.first() : null;
         if (next != null) {
            restore(next);
            active = next;
         } else {
            Vars.state = new GameState();
            Vars.world = new World();
         }
      }

      for (Player p : inst.players) {
         playerWorlds.remove(p.id);
      }

      Entries var4 = conWorlds.entries().iterator();

      while (var4.hasNext()) {
         Entry<NetConnection, mindustry.game.MultiWorld.Instance> e = (Entry<NetConnection, mindustry.game.MultiWorld.Instance>)var4.next();
         if (e.value == inst) {
            conWorlds.remove((NetConnection)e.key);
         }
      }

      inst.players.clear();
      System.gc();
   }

   public static void saveInstance(mindustry.game.MultiWorld.Instance inst) {
      if (inst.loaded && inst.sector != null) {
         if (inst.state == null || !inst.state.isCampaign() || !inst.state.gameOver) {
            activate(inst);

            try {
               inst.sector.saveInfo();
               Fi file = sectorFile(inst.sector);
               Fi tmp = file.sibling("mworld-save.tmp");
               SaveIO.save(tmp);
               tmp.moveTo(file);
               Log.info("[multiworld] saved sector world @", new Object[]{inst.name()});
            } catch (Throwable var3) {
               Log.err("[multiworld] failed to save sector world @", new Object[]{var3, inst.name()});
            }
         }
      }
   }

   public static void saveAll() {
      for (mindustry.game.MultiWorld.Instance inst : instances.copy()) {
         try {
            saveInstance(inst);
         } catch (Throwable var3) {
            Log.err("[multiworld] saveAll failed for @", new Object[]{var3, inst.name()});
         }
      }
   }

   public static boolean hasInstances() {
      return !instances.isEmpty();
   }

   public static synchronized void shutdownAll() {
      saveAll();

      for (int i = instances.size - 1; i >= 0; i--) {
         destroy((mindustry.game.MultiWorld.Instance)instances.get(i));
      }

      instances.clear();
      playerWorlds.clear();
      conWorlds.clear();
      active = null;
      Vars.state = new GameState();
      Vars.world = new World();
      Log.info("[multiworld] shut down: all sector worlds saved and unloaded");
   }

   static void unload(mindustry.game.MultiWorld.Instance inst) {
      saveInstance(inst);
      Log.info("[multiworld] unloading sector world @", new Object[]{inst.name()});
      destroy(inst);
   }

   public static synchronized void abandonSector(Sector sector) {
      if (sector != null) {
         mindustry.game.MultiWorld.Instance inst = find(sector);
         if (inst != null) {
            if (inst.players.size > 0) {
               Log.info("[multiworld] abandoned sector @ keeps running: @ player(s) still inside", new Object[]{inst.name(), inst.players.size});
            } else {
               Log.info("[multiworld] tearing down abandoned sector world @", new Object[]{inst.name()});
               destroy(inst);
            }
         }

         try {
            sectorFile(sector).delete();
         } catch (Throwable var3) {
            Log.err("[multiworld] failed to delete save of abandoned sector", var3);
         }
      }
   }

   @Nullable
   public static mindustry.game.MultiWorld.Instance find(Sector sector) {
      if (sector == null) {
         return null;
      } else {
         for (int i = 0; i < instances.size; i++) {
            if (((mindustry.game.MultiWorld.Instance)instances.get(i)).sector == sector) {
               return (mindustry.game.MultiWorld.Instance)instances.get(i);
            }
         }

         return null;
      }
   }

   @Nullable
   public static mindustry.game.MultiWorld.Instance instanceOf(Player player) {
      return player == null ? null : (mindustry.game.MultiWorld.Instance)playerWorlds.get(player.id);
   }

   @Nullable
   public static mindustry.game.MultiWorld.Instance instanceOf(NetConnection con) {
      return con == null ? null : (mindustry.game.MultiWorld.Instance)conWorlds.get(con);
   }

   public static Seq<Player> allPlayers() {
      Seq<Player> out = new Seq();

      for (int i = 0; i < instances.size; i++) {
         out.addAll(((mindustry.game.MultiWorld.Instance)instances.get(i)).players);
      }

      return out;
   }

   public static int totalPlayers() {
      int count = 0;

      for (int i = 0; i < instances.size; i++) {
         count += ((mindustry.game.MultiWorld.Instance)instances.get(i)).players.size;
      }

      return count;
   }

   public static boolean enabled() {
      return Vars.net.server() && instances.size > 0;
   }

   @Nullable
   public static mindustry.game.MultiWorld.Instance activeInstance() {
      return active;
   }

   public static void syncAllNet() {
      for (int i = 0; i < instances.size; i++) {
         mindustry.game.MultiWorld.Instance inst = (mindustry.game.MultiWorld.Instance)instances.get(i);
         if (inst.loaded) {
            activate(inst);
            Vars.netServer.syncInstance(inst);
         }
      }
   }

   public static void updateAll() {
      if (!instances.isEmpty()) {
         Time.setInternalTime(Time.getInternalTime() + Time.delta);

         for (int i = 0; i < instances.size; i++) {
            mindustry.game.MultiWorld.Instance inst = (mindustry.game.MultiWorld.Instance)instances.get(i);
            if (inst.loaded) {
               activate(inst);
               Events.fire(Trigger.update);
               if (inst.state.isGame()) {
                  Vars.logic.updateWorldState();
                  Vars.universe.updateSectorLight();
               }

               runTimers();
               if (Vars.net.server() && inst.state.isCampaign()) {
                  inst.autosaveTime = inst.autosaveTime + Time.delta;
                  if (inst.autosaveTime > 7200.0F) {
                     inst.autosaveTime = 0.0F;
                     saveInstance(inst);
                  }

                  if (inst.players.isEmpty() && inst.state.isGame()) {
                     inst.emptyTime = inst.emptyTime + Time.delta;
                     if (inst.emptyTime > 7200.0F) {
                        unload(inst);
                        if (active == null) {
                           return;
                        }
                     }
                  } else {
                     inst.emptyTime = 0.0F;
                  }
               }
            }
         }

         Vars.universe.updateCampaign();
         Vars.logic.updateResearchSync();
         rosterTimer = rosterTimer + Time.delta;
         if (rosterTimer >= 60.0F) {
            rosterTimer = 0.0F;
            syncRoster();
         }
      }
   }

   public static void runSingleWorldTimers() {
      runTimers();
   }

   static void runTimers() {
      Seq<DelayRun> runs = Time.getRuns();

      try {
         runRemoval.clear();
         float delta = Time.delta;

         for (int i = 0; i < runs.size; i++) {
            DelayRun run = (DelayRun)runs.get(i);
            float delay = runDelayField.getFloat(run) - delta;
            runDelayField.setFloat(run, delay);
            if (delay <= 0.0F) {
               Runnable finish = (Runnable)runFinishField.get(run);
               if (finish != null) {
                  finish.run();
               }

               runRemoval.add(run);
               Pools.free(run);
            }
         }

         runs.removeAll(runRemoval);
      } catch (Throwable var6) {
         Log.err("[multiworld] timer error", var6);
      }
   }

   public static void activateLocalPlayerWorld() {
      if (!Vars.headless) {
         mindustry.game.MultiWorld.Instance inst = instanceOf(Vars.player);
         if (inst != null && inst != active) {
            activate(inst);
         }
      }
   }

   public static synchronized void movePlayerToSector(Player p, Sector sector) {
      if (!Vars.headless && instanceOf(Vars.player) == null && Vars.state.isGame() && Vars.state.isCampaign() && Vars.state.getSector() != null) {
         Log.info("[multiworld] adopting current host world before travel");
         adopt();
      }

      mindustry.game.MultiWorld.Instance dead = find(sector);
      if (dead != null && dead.state != null && dead.state.isGame() && dead.state.gameOver) {
         Log.info("[multiworld] sector @ is lost: fresh landing for @", new Object[]{dead.name(), p.plainName()});
         destroy(dead);

         try {
            sectorFile(sector).delete();
         } catch (Throwable var8) {
            Log.err("[multiworld] failed to delete save of lost sector", var8);
         }
      }

      mindustry.game.MultiWorld.Instance target = getOrLoad(sector);
      if (target == null) {
         Log.info("[multiworld] fresh landing retry for sector @ after failed load", sector.planet.name + ":" + sector.id);
         try {
            sectorFile(sector).delete();
         } catch (Throwable var7) {
            Log.err("[multiworld] failed to delete save of failed sector", var7);
         }
         target = getOrLoad(sector);
      }

      if (target == null) {
         if (p.con != null) {
            p.sendMessage(Core.bundle.get("party.launch.timeout"));
         }
      } else {
         mindustry.game.MultiWorld.Instance src = instanceOf(p);
         if (src == target) {
            if (p.con != null && !p.con.hasConnected) {
            }
         } else {
            int oldId = p.id;
            boolean wasLocal = p.con == null;
            if (src != null) {
               activate(src);
               p.clearUnit();
               p.remove();
               src.players.remove(p);
               playerWorlds.remove(oldId);
               Call.playerDisconnect(oldId);
            }

            activate(target);
            Player np = Player.create();
            np.name = p.name;
            np.color.set(p.color).a(1.0F);
            np.admin = p.admin;
            np.locale = p.locale;
            np.team(target.state.rules.defaultTeam);
            np.con = p.con;
            if (np.con != null) {
               np.con.player = np;
               conWorlds.put(np.con, target);
            }

            target.players.add(np);
            playerWorlds.put(np.id, target);
            np.add();
            np.deathTimer = 60.0F;
            np.update();
            mindustry.game.PartySystem.remapPlayer(oldId, np.id);
            mindustry.game.PartySystem.playerSectors.put(np.id, mindustry.game.PartySystem.sectorName(sector));
            mindustry.game.PartySystem.sync();
            SpaceInfo.sendToAll();
            if (wasLocal) {
               hostRebind(np);
            } else {
               Call.sectorSwitching(np.con);
               Call.worldDataBegin(np.con);
               Vars.netServer.sendWorldData(np);
            }

            Log.info("[multiworld] moved player @ (@) from @ to @", new Object[]{p.plainName(), oldId, src == null ? "?" : src.name(), target.name()});
            syncRoster();
         }
      }
   }

   static void hostRebind(Player np) {
      Vars.netClient.removedPublic().clear();
      Vars.netClient.connectingPublic(false);
      Vars.net.setClientLoaded(true);
      Vars.player = np;
      Events.fire(new WorldLoadEvent());
      if (Vars.ui != null) {
         Vars.ui.loadfrag.hide();
      }

      if (Vars.control != null && Vars.control.input != null) {
         Vars.control.input.reset();
      }

      Vars.state.set(State.playing);
      Time.runTask(40.0F, Vars.platform::updateRPC);
   }

   @Nullable
   public static synchronized mindustry.game.MultiWorld.Instance assignInstance(NetConnection con, Player player) {
      if (instances.isEmpty() && Vars.state.isGame() && !Vars.state.isCampaign()) {
         return null;
      } else {
         if (instances.isEmpty() && Vars.state.isGame() && Vars.state.isCampaign()) {
            adopt();
         }

         mindustry.game.MultiWorld.Instance best = null;

         for (mindustry.game.MultiWorld.Instance inst : instances) {
            if (inst.state.isGame() && (best == null || inst.players.size > best.players.size)) {
               best = inst;
            }
         }

         if (best == null) {
            Sector entry = entrySector();
            if (entry != null) {
               best = getOrLoad(entry);
            }
         }

         if (best == null) {
            return null;
         } else {
            best.players.add(player);
            playerWorlds.put(player.id, best);
            conWorlds.put(con, best);
            activate(best);
            if (best.sector != null) {
               mindustry.game.PartySystem.playerSectors.put(player.id, mindustry.game.PartySystem.sectorName(best.sector));
               mindustry.game.PartySystem.sync();
            }

            return best;
         }
      }
   }

   public static synchronized void removeConnection(NetConnection con) {
      mindustry.game.MultiWorld.Instance inst = (mindustry.game.MultiWorld.Instance)conWorlds.get(con);
      if (inst != null) {
         conWorlds.remove(con);
         if (con.player != null) {
            inst.players.remove(con.player);
            playerWorlds.remove(con.player.id);
            mindustry.game.PartySystem.playerSectors.remove(con.player.id);
            mindustry.game.PartySystem.sync();
         }
      }
   }

   public static boolean filtering() {
      return !globalBroadcast && active != null && active.loaded;
   }

   public static boolean accepts(NetConnection con) {
      return !filtering() ? true : conWorlds.get(con) == active;
   }

   public static void withGlobalBroadcast(Runnable run) {
      globalBroadcast = true;

      try {
         run.run();
      } finally {
         globalBroadcast = false;
      }
   }

   public static void syncRoster() {
      StringBuilder str = new StringBuilder();
      int count = 0;

      for (int i = 0; i < instances.size; i++) {
         mindustry.game.MultiWorld.Instance inst = (mindustry.game.MultiWorld.Instance)instances.get(i);
         String sname = inst.sector == null ? "" : mindustry.game.PartySystem.sectorName(inst.sector);

         for (Player p : inst.players) {
            str.append(count == 0 ? "" : "|")
               .append(p.id)
               .append(';')
               .append(sname)
               .append(';')
               .append(Strings.stripColors(p.name))
               .append(';')
               .append(p.team().id)
               .append(';')
               .append(p.admin ? "1" : "0");
            count++;
         }
      }

      String data = count + "|" + str;
      withGlobalBroadcast(() -> Call.syncPlayerRoster(data));
      if (!Vars.headless) {
         clientRoster.clear();
         parseRoster(data);
      }
   }

   @Remote(targets = Loc.server)
      public static void syncPlayerRoster(String data) {
      if (Vars.net.client() && data != null) {
         clientRoster.clear();
         parseRoster(data);
         Events.fire(new mindustry.game.MultiWorld.RosterUpdateEvent());
      }
   }

   static void parseRoster(String data) {
      try {
         if (data == null || data.isEmpty()) {
            return;
         }

         String[] toks = data.split("\\|");

         for (int i = 1; i < toks.length; i++) {
            String[] kv = toks[i].split(";", 5);
            if (kv.length >= 5) {
               clientRoster.put(Integer.parseInt(kv[0]), new String[]{kv[1], kv[2], kv[3], kv[4]});
            }
         }
      } catch (Exception var4) {
         Log.err("failed to parse player roster", var4);
      }
   }

   static {
      try {
         Seq<Field> fields = new Seq();

         for (Field f : Groups.class.getDeclaredFields()) {
            int mod = f.getModifiers();
            if (Modifier.isStatic(mod) && f.getType() == EntityGroup.class) {
               f.setAccessible(true);
               fields.add(f);
            }
         }

         groupFields = (Field[])fields.toArray(Field.class);
         runDelayField = DelayRun.class.getDeclaredField("delay");
         runDelayField.setAccessible(true);
         runFinishField = DelayRun.class.getDeclaredField("finish");
         runFinishField.setAccessible(true);
      } catch (Throwable var6) {
         throw new RuntimeException(var6);
      }

      clientRoster = new ObjectMap();
   }

   public static class Instance {
      public Sector sector;
      public GameState state;
      public World world;
      public WaveSpawner spawner;
      public BlockIndexer indexer;
      public Pathfinder pathfinder;
      public FogControl fogControl;
      public ControlPathfinder controlPath;
      public Seq<Player> players = new Seq();
      public IntSet healthChanged = new IntSet();
      public Timekeeper blockSyncTime = Timekeeper.ofSeconds(6.0F);
      public Timekeeper healthSyncTime = Timekeeper.ofSeconds(0.5F);
      public Timekeeper planPreviewSyncTime = Timekeeper.ofSeconds(0.5F);
      public long snapshotSyncTime;
      public Seq<DelayRun> runs = new Seq();
      public EntityGroup[] groups;
      public long seed0;
      public long seed1;
      public float emptyTime;
      public float autosaveTime;
      public boolean loaded;

      public String name() {
         return this.sector == null ? "?" : mindustry.game.PartySystem.sectorName(this.sector);
      }
   }

   public static class RosterUpdateEvent {
   }
}
