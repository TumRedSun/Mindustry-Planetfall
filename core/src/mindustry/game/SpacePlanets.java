package mindustry.game;

import mindustry.annotations.Annotations.*;

import arc.Core;
import arc.Events;
import arc.graphics.Color;
import arc.math.Mathf;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.struct.ObjectMap.Entries;
import arc.struct.ObjectMap.Entry;
import arc.util.Log;
import arc.util.Nullable;
import arc.util.Strings;
import arc.util.Time;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;
import mindustry.Vars;
import mindustry.content.Planets;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.graphics.g3d.HexSkyMesh;
import mindustry.graphics.g3d.NoiseMesh;
import mindustry.net.Host;
import mindustry.type.Planet;

public class SpacePlanets {
   static Seq<String> manual = new Seq();
   static ObjectMap<String, Planet> planets = new ObjectMap();
   static ObjectMap<Planet, Host> hosts = new ObjectMap();
   static ObjectMap<String, Long> lastSeen = new ObjectMap();
   static final long staleTimeout = 20000L;
   public static boolean planetAfterJoin = false;
   private static final Color[] palette = new Color[]{
      Color.valueOf("5cd4f7"), Color.valueOf("f7b25c"), Color.valueOf("a4f75c"), Color.valueOf("f75cb0"), Color.valueOf("c35cf7"), Color.valueOf("f7e75c")
   };
   private static int nextColor = 0;
   private static int createdPlanets = 0;

   public static void init() {
      try {
         manual = (Seq<String>)Core.settings.getJson("space-manual-servers", Seq.class, String.class, Seq::new);
      } catch (Throwable var1) {
         manual = new Seq();
      }

      Events.on(WorldLoadEvent.class, e -> {
         if (planetAfterJoin && Vars.net.client()) {
            planetAfterJoin = false;
            Core.app.post(() -> Vars.ui.planet.show());
         }
      });
   }

   @Remote(targets = Loc.server, variants = Variant.both)
      public static void sectorSwitching() {
      if (Vars.net.client()) {
         planetAfterJoin = true;
      }
   }

   public static void beginDiscovery() {
      Vars.net.discoverServers(mindustry.game.SpacePlanets::addHost, mindustry.game.SpacePlanets::checkStale);

      for (String key : manual) {
         String[] parts = key.split(":");
         if (parts.length == 2) {
            try {
               Vars.net.pingHost(parts[0], Strings.parseInt(parts[1], 6567), mindustry.game.SpacePlanets::addHost, e -> {});
            } catch (Exception var4) {
            }
         }
      }
   }

   public static void addHost(Host host) {
      Core.app.post(() -> {
         if (host != null && host.address != null && !host.address.isEmpty()) {
            if (isSelfHost(host)) {
               removePlanet(host.address + ":" + host.port);
            } else {
               String key = host.address + ":" + host.port;
               Planet planet = (Planet)planets.get(key, (Planet)null);
               if (planet == null) {
                  planet = createServerPlanet(key, host.name, host.address, host.port);
               }

               hosts.put(planet, host);
               lastSeen.put(key, Time.millis());
               if (Vars.ui.planet != null && Vars.ui.planet.isShown()) {
                  Vars.ui.planet.rebuildPlanetList();
               }
            }
         }
      });
   }

   public static void checkStale() {
      Core.app.post(() -> {
         boolean changed = false;
         ObjectMap<String, Planet> copy = new ObjectMap(planets);
         Entries var2 = copy.entries().iterator();

         while (var2.hasNext()) {
            Entry<String, Planet> e = (Entry<String, Planet>)var2.next();
            long seen = (Long)lastSeen.get((String)e.key, 0L);
            if (Time.timeSinceMillis(seen) > 20000L) {
               Planet planet = (Planet)e.value;
               planets.remove((String)e.key);
               lastSeen.remove((String)e.key);
               hosts.remove(planet);
               Vars.content.planets().remove(planet);
               if (planet.parent != null) {
                  planet.parent.children.remove(planet);
               }

               changed = true;
               Log.info("[space] removed stale server planet @", new Object[]{e.key});
            }
         }

         if (changed && Vars.ui.planet != null && Vars.ui.planet.isShown()) {
            Vars.ui.planet.rebuildPlanetList();
         }
      });
   }

   public static void addManual(String address, int port) {
      String key = address + ":" + port;
      if (!manual.contains(key)) {
         manual.add(key);
         Core.settings.putJson("space-manual-servers", String.class, manual);
      }

      Vars.net.pingHost(address, port, mindustry.game.SpacePlanets::addHost, e -> Vars.ui.showErrorMessage("@space.unreachable"));
   }

   static boolean isSelfHost(Host host) {
      if (host != null && Vars.net.server() && host.port == 6567) {
         String a = host.address;
         if (a == null) {
            return false;
         } else if (!a.equals("127.0.0.1") && !a.equals("localhost")) {
            try {
               Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();

               while (nis != null && nis.hasMoreElements()) {
                  Enumeration<InetAddress> ias = nis.nextElement().getInetAddresses();

                  while (ias.hasMoreElements()) {
                     if (ias.nextElement().getHostAddress().equals(a)) {
                        return true;
                     }
                  }
               }
            } catch (Exception var4) {
            }

            return false;
         } else {
            return true;
         }
      } else {
         return false;
      }
   }

   static void removePlanet(String key) {
      Planet planet = (Planet)planets.remove(key);
      if (planet != null) {
         lastSeen.remove(key);
         hosts.remove(planet);
         Vars.content.planets().remove(planet);
         if (planet.parent != null) {
            planet.parent.children.remove(planet);
         }

         Log.info("[space] removed own-server planet @", new Object[]{key});
         if (Vars.ui.planet != null && Vars.ui.planet.isShown()) {
            Vars.ui.planet.rebuildPlanetList();
         }
      }
   }

   static Planet createServerPlanet(String key, String name, String address, int port) {
      int idx = createdPlanets++;
      final Color base = palette[idx % palette.length];
      final Color cloud = base.cpy().a(0.7F);
      final int seed = key.hashCode();
      Planet planet = new Planet("srv-" + idx, Planets.sun, 0.6F) {
         {
            this.hasAtmosphere = true;
            this.updateLighting = false;
            this.camRadius = 0.75F;
            this.clipRadius = 2.5F;
            this.minZoom = 0.8F;
            this.drawOrbit = true;
            this.icon = "commandRally";
            this.iconColor = base;
            this.atmosphereColor = base;
            this.atmosphereRadIn = 0.02F;
            this.atmosphereRadOut = 0.35F;
            this.orbitOffset = Mathf.randomSeed(seed, 360.0F);
            this.meshLoader = () -> new NoiseMesh(this, seed, 2, base, this.radius, 2, 0.55F, 14.0F, 0.5F);
            this.cloudMeshLoader = () -> new HexSkyMesh(this, 2, 0.15F, 0.14F, 5, cloud, 2, 0.42F, 1.0F, 0.43F);
         }
      };
      planet.localizedName = name != null && !name.isEmpty() ? name : address;
      planet.orbitRadius += idx * 0.8F;
      if (!Vars.headless) {
         planet.load();
      }

      planets.put(key, planet);
      return planet;
   }

   public static boolean isServerPlanet(Planet planet) {
      return planets.containsValue(planet, true);
   }

   public static Seq<Planet> all() {
      return planets.values().toSeq();
   }

   @Nullable
   public static Host hostOf(Planet planet) {
      return (Host)hosts.get(planet, (Host)null);
   }

   public static void connect(Planet planet) {
      Host host = (Host)hosts.get(planet, (Host)null);
      if (host != null) {
         if (Vars.player.name.trim().isEmpty()) {
            Vars.ui.showInfo("@noname");
         } else {
            planetAfterJoin = true;
            Vars.ui.planet.hide();
            Vars.ui.join.connect(host.address, host.port);
         }
      }
   }
}
