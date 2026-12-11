package mindustry.game;

import arc.*;
import arc.files.*;
import arc.graphics.*;
import arc.graphics.Pixmap.*;
import arc.math.*;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.annotations.Annotations.*;
import mindustry.content.Planets;
import mindustry.ctype.ContentType;
import mindustry.game.EventType.*;
import mindustry.game.SpaceInfo.PlanetInfo;
import mindustry.game.SpacePlanets.SecState;
import mindustry.gen.Call;
import mindustry.graphics.g3d.*;
import mindustry.net.Host;
import mindustry.type.Planet;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

/** Tracks campaign planets advertised by remote multiplayer hosts (LAN discovery + manual servers)
 * and builds matching client-side planets for the space menu. */
public class SpacePlanets{
    static Seq<String> manual = new Seq<>();
    static ObjectMap<String, Planet> planets = new ObjectMap<>();
    static ObjectMap<Planet, Host> hosts = new ObjectMap<>();
    static ObjectMap<String, Host> hostsByKey = new ObjectMap<>();
    static ObjectMap<String, Seq<PlanetInfo>> hostInfos = new ObjectMap<>();
    static ObjectMap<Planet, SecState> states = new ObjectMap<>();
    static ObjectMap<String, Long> lastSeen = new ObjectMap<>();
    static final long staleTimeout = 600_000L;
    public static boolean planetAfterJoin = false;
    public static String pendingSector = "";
    public static String lastConnected = "";

    private static final Color[] palette = {Color.valueOf("5cd4f7"), Color.valueOf("f7b25c"), Color.valueOf("a4f75c"), Color.valueOf("f75cb0"), Color.valueOf("c35cf7"), Color.valueOf("f7e75c")};
    private static int nextColor = 0;

    public static void init(){
        try{
            manual = Core.settings.getJson("space-manual-servers", Seq.class, String.class, Seq::new);
        }catch(Throwable t){
            manual = new Seq<>();
        }

        Events.on(ClientServerConnectEvent.class, e -> lastConnected = e.ip + ":" + e.port);

        Events.on(WorldLoadEvent.class, e -> {
            if(planetAfterJoin && Vars.net.client()){
                planetAfterJoin = false;
                String target = pendingSector;
                pendingSector = "";
                Core.app.post(() -> {
                    Vars.ui.planet.show();
                    //re-request the sector the player actually picked, not just whatever
                    //world the server happens to spawn them into
                    if(!target.isEmpty()){
                        Call.requestSectorLaunch(target);
                    }
                });
            }
        });

        Events.on(ClientLoadEvent.class, e -> {
            if(Vars.net.client() && planetAfterJoin && !pendingSector.isEmpty()){
                planetAfterJoin = false;
                String target = pendingSector;
                pendingSector = "";
                Core.app.post(() -> Call.requestSectorLaunch(target));
            }
        });

        //whenever the host sends new space info, refresh that host's planets
        Events.on(SpaceInfo.SpaceInfoEvent.class, e -> {
            if(Vars.net.client() && !lastConnected.isEmpty()){
                storeHostInfo(lastConnected);
                rebuildHost(lastConnected);
            }
        });

        if(OS.hasProp("space.test")){
            Events.on(ClientLoadEvent.class, e -> Core.app.post(() -> {
                Host h = new Host(10, "TestHost", "127.0.0.1", 6568, "", 0, 1, 0, "test", Gamemode.survival, 16, "", null);
                Seq<PlanetInfo> infos = new Seq<>();
                infos.add(testInfo("serpulo", "TestNick"));
                infos.add(testInfo("tantros", "TestNick2"));
                infos.add(testInfo("notva", "TestNick3"));
                h.planets = infos;
                addHost(h);
                Log.info("[space] test host injected");

                Time.runTask(60f, () -> {
                    Vars.ui.planet.showSpace();
                    Time.runTask(60f, () -> {
                        Planet p = all().find(x -> "serpulo".equals(sourceName(x)));
                        if(p != null){
                            Vars.ui.planet.viewPlanet(p, false);
                        }

                        Time.runTask(120f, SpacePlanets::testScreenshot);
                        Time.runTask(150f, () -> {
                            Planet p2 = all().find(x -> "notva".equals(sourceName(x)));
                            if(p2 != null){
                                Vars.ui.planet.viewPlanet(p2, false);
                            }

                            Time.runTask(120f, SpacePlanets::testScreenshot);
                        });
                    });
                });
            }));
        }
    }

    static PlanetInfo testInfo(String name, String owner){
        PlanetInfo info = new PlanetInfo();
        info.name = name;
        info.localized = owner;
        Planet real = Vars.content.getByName(ContentType.planet, name);
        info.sectors = real != null && real.sectors.size != 0 ? real.sectors.size : 1;
        info.color = real == null ? "ffffff" : real.iconColor.toString();

        for(int i = 0; i < Math.min(30, info.sectors); i++){
            info.open.add(i);
        }

        info.bases.add(0);
        info.playing.add(0);
        return info;
    }

    static void testScreenshot(){
        try{
            int w = Core.graphics.getWidth();
            int h = Core.graphics.getHeight();
            byte[] lines = ScreenUtils.getFrameBufferPixels(0, 0, w, h, true);
            for(int i = 3; i < lines.length; i += 4){
                lines[i] = (byte)255;
            }
            Pixmap pix = new Pixmap(w, h);
            Buffers.copy(lines, 0, pix.pixels, lines.length);
            Fi file = Core.settings.getDataDirectory().child("screenshots/").child("space-test-" + Time.millis() + ".png");
            PixmapIO.writePng(file, pix);
            pix.dispose();
            Log.info("[space] screenshot saved: @", file);
        }catch(Throwable t){
            Log.err("[space] screenshot failed", t);
        }
    }

    /** Keeps a copy of the currently connected host's planet infos in memory. */
    static void storeHostInfo(String key){
        if(!SpaceInfo.serverPlanets.isEmpty()){
            Seq<PlanetInfo> infos = new Seq<>();
            for(PlanetInfo info : SpaceInfo.serverPlanets.values()){
                infos.add(info);
            }
            hostInfos.put(key, infos);
        }
    }

    static Seq<PlanetInfo> loadHostInfo(String key){
        return hostInfos.get(key);
    }

    @Remote(targets = Loc.server, variants = Variant.both)
    public static void sectorSwitching(){
        if(Vars.net.client()){
            planetAfterJoin = true;
        }
    }

    public static void beginDiscovery(){
        Vars.net.discoverServers(SpacePlanets::addHost, SpacePlanets::checkStale);

        for(String key : manual){
            String[] parts = key.split(":");
            if(parts.length == 2){
                try{
                    Vars.net.pingHost(parts[0], Strings.parseInt(parts[1], 6567), SpacePlanets::addHost, e -> {});
                }catch(Exception e){
                    //ignore unreachable manual servers
                }
            }
        }
    }

    public static void addHost(Host host){
        Core.app.post(() -> {
            if(host == null || host.address == null || host.address.isEmpty()){
                return;
            }
            if(isSelfHost(host)){
                removeHost(host.address + ":" + host.port);
                return;
            }

            String key = host.address + ":" + host.port;
            hostsByKey.put(key, host);
            lastSeen.put(key, Time.millis());
            Seq<PlanetInfo> pingInfos = host.planets;

            if(pingInfos != null && pingInfos.size > 0){
                Seq<PlanetInfo> prev = loadHostInfo(key);
                hostInfos.put(key, pingInfos);
                if(!hasHostPlanets(key)){
                    buildHostPlanets(key, host);
                    if(Vars.ui.planet != null && Vars.ui.planet.isShown()){
                        Vars.ui.planet.rebuildPlanetList();
                    }
                }else if(!sameInfos(pingInfos, prev)){
                    buildHostPlanets(key, host);
                    if(Vars.ui.planet != null && Vars.ui.planet.isShown()){
                        Vars.ui.planet.rebuildPlanetList();
                    }
                }
            }else if(!hasHostPlanets(key)){
                buildHostPlanets(key, host);
                if(Vars.ui.planet != null && Vars.ui.planet.isShown()){
                    Vars.ui.planet.rebuildPlanetList();
                }
            }
        });
    }

    static boolean hasHostPlanets(String key){
        for(String k : planets.keys()){
            if(hostKeyOf(k).equals(key)){
                return true;
            }
        }
        return false;
    }

    static boolean sameInfos(Seq<PlanetInfo> a, Seq<PlanetInfo> b){
        if(a == null || b == null || a.size != b.size){
            return false;
        }
        for(PlanetInfo ia : a){
            PlanetInfo ib = b.find(i -> i.name.equals(ia.name));
            if(ib == null || ib.sectors != ia.sectors || ib.open.size != ia.open.size || ib.bases.size != ia.bases.size || ib.playing.size != ia.playing.size){
                return false;
            }
        }
        return true;
    }

    public static void checkStale(){
        Core.app.post(() -> {
            boolean changed = false;
            ObjectMap<String, Planet> copy = new ObjectMap<>(planets);
            for(ObjectMap.Entry<String, Planet> e : copy.entries()){
                String hostKey = hostKeyOf(e.key);
                long seen = lastSeen.get(hostKey, 0L);
                if(Time.timeSinceMillis(seen) > staleTimeout){
                    Planet planet = e.value;
                    planets.remove(e.key);
                    lastSeen.remove(hostKey);
                    hosts.remove(planet);
                    states.remove(planet);
                    Vars.content.planets().remove(planet);
                    if(planet.parent != null){
                        planet.parent.children.remove(planet);
                    }
                    disposeMeshes(planet);
                    changed = true;
                    Log.info("[space] removed stale server planet @", e.key);
                }
            }

            if(changed && Vars.ui.planet != null && Vars.ui.planet.isShown()){
                Vars.ui.planet.rebuildPlanetList();
            }
        });
    }

    public static void addManual(String address, int port){
        String key = address + ":" + port;
        if(!manual.contains(key)){
            manual.add(key);
            Core.settings.putJson("space-manual-servers", String.class, manual);
        }

        Vars.net.pingHost(address, port, SpacePlanets::addHost, e -> Vars.ui.showErrorMessage("@space.unreachable"));
    }

    /** @return true if this host is our own machine (don't show own planets in the menu). */
    static boolean isSelfHost(Host host){
        if(host == null || !Vars.net.server() || host.port != 6567){
            return false;
        }
        String a = host.address;
        if(a == null){
            return false;
        }
        if(a.equals("127.0.0.1") || a.equals("localhost")){
            return true;
        }
        try{
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while(nis != null && nis.hasMoreElements()){
                Enumeration<InetAddress> ias = nis.nextElement().getInetAddresses();
                while(ias.hasMoreElements()){
                    if(ias.nextElement().getHostAddress().equals(a)){
                        return true;
                    }
                }
            }
        }catch(Exception e){
            //ignore lookup failures
        }
        return false;
    }

    static String hostKeyOf(String planetKey){
        int idx = planetKey.indexOf('/');
        return idx < 0 ? planetKey : planetKey.substring(0, idx);
    }

    static void removeHost(String key){
        ObjectMap<String, Planet> copy = new ObjectMap<>(planets);
        for(ObjectMap.Entry<String, Planet> e : copy.entries()){
            if(hostKeyOf(e.key).equals(key)){
                Planet planet = e.value;
                planets.remove(e.key);
                hosts.remove(planet);
                states.remove(planet);
                Vars.content.planets().remove(planet);
                if(planet.parent != null){
                    planet.parent.children.remove(planet);
                }
                disposeMeshes(planet);
            }
        }

        lastSeen.remove(key);
        Log.info("[space] removed own-server planets @", key);
        if(Vars.ui.planet != null && Vars.ui.planet.isShown()){
            Vars.ui.planet.rebuildPlanetList();
        }
    }

    /** Frees GPU meshes of a removed server planet; must run on the GL thread. */
    public static void disposeMeshes(Planet planet){
        try{
            if(planet.mesh != null){
                planet.mesh.dispose();
            }
            if(planet.cloudMesh != null){
                planet.cloudMesh.dispose();
            }
        }catch(Throwable t){
            Log.err("[space] failed to dispose planet meshes for @", t, planet.name);
        }
    }

    /** Clears all Planetfall space state before a mod hot-reload.
     * All tracked Planet objects reference old content and are replaced by the content reload. */
    public static void resetForReload(){
        for(Planet planet : planets.values()){
            disposeMeshes(planet);
        }
        planets.clear();
        hosts.clear();
        hostsByKey.clear();
        hostInfos.clear();
        states.clear();
        lastSeen.clear();
        nextColor = 0;
        planetAfterJoin = false;
        pendingSector = "";
        lastConnected = "";
    }

    static void buildHostPlanets(String key, Host host){
        Seq<PlanetInfo> infos = loadHostInfo(key);

        if(infos != null && !infos.isEmpty()){
            ObjectSet<String> wanted = new ObjectSet<>();
            for(PlanetInfo info : infos){
                wanted.add(key + "/" + info.name);
            }

            //remove planets of this host that are no longer advertised
            ObjectMap<String, Planet> copy = new ObjectMap<>(planets);
            for(ObjectMap.Entry<String, Planet> e : copy.entries()){
                if(hostKeyOf(e.key).equals(key) && !wanted.contains(e.key)){
                    Planet old = e.value;
                    planets.remove(e.key);
                    hosts.remove(old);
                    states.remove(old);
                    Vars.content.planets().remove(old);
                    if(old.parent != null){
                        old.parent.children.remove(old);
                    }
                }
            }

            int idx = 0;
            for(PlanetInfo info : infos){
                String pkey = key + "/" + info.name;
                Planet existing = planets.get(pkey);
                if(existing != null){
                    SecState st = states.get(existing);
                    if(st != null){
                        st.info = info;
                        st.open.clear();
                        st.bases.clear();
                        st.playing.clear();
                        fillSet(st.open, info.open, existing.sectors.size);
                        fillSet(st.bases, info.bases, existing.sectors.size);
                        fillSet(st.playing, info.playing, existing.sectors.size);
                    }

                    if(!info.localized.isEmpty()){
                        existing.localizedName = info.localized;
                    }
                }else{
                    Planet real = Vars.content.getByName(ContentType.planet, info.name);
                    Planet planet = createMatchedPlanet(pkey, info, host, real, idx);
                    if(planet == null){
                        planet = createPlaceholderPlanet(pkey, info.localized.isEmpty() ? info.name : info.localized, host.address, host.port);
                    }

                    planets.put(pkey, planet);
                    hosts.put(planet, host);
                }

                idx++;
            }
        }else if(!planets.containsKey(key)){
            //no planet data: show a placeholder so the host is still connectable
            String name = host.name;
            Planet planet = createPlaceholderPlanet(key, name == null || name.isEmpty() ? host.address : name, host.address, host.port);
            planets.put(key, planet);
            hosts.put(planet, host);
        }
    }

    static void rebuildHost(String key){
        Host host = hostsByKey.get(key);
        if(host == null){
            String[] parts = key.split(":", 2);
            if(parts.length != 2){
                return;
            }
            host = new Host(2, parts[0], parts[0], "", 0, 0, 0, "custom", Gamemode.survival, 0, "", null);
        }

        buildHostPlanets(key, host);
        if(Vars.ui.planet != null && Vars.ui.planet.isShown()){
            Vars.ui.planet.rebuildPlanetList();
        }
    }

    static Planet createPlaceholderPlanet(String key, String name, String address, int port){
        final Color base = palette[Math.abs(key.hashCode()) % palette.length];
        final Color cloud = base.cpy().a(0.7f);
        //deterministic orbit params: rebuilt planets keep their orbital position,
        //so the menu never shows the host planet "drifting" away between rebuilds
        final int seed = key.hashCode();

        Planet planet = new Planet("srv-h" + Integer.toHexString(Math.abs(key.hashCode())), Planets.sun, 0.6f){{
            hasAtmosphere = true;
            updateLighting = false;
            camRadius = 0.75f;
            clipRadius = 2.5f;
            minZoom = 0.8f;
            drawOrbit = true;
            icon = "commandRally";
            iconColor = base;
            atmosphereColor = base;
            atmosphereRadIn = 0.02f;
            atmosphereRadOut = 0.35f;
            orbitOffset = Mathf.randomSeed(seed, 360f);
            meshLoader = () -> new NoiseMesh(this, seed, 2, base, radius, 2, 0.55f, 14f, 0.5f);
            cloudMeshLoader = () -> new HexSkyMesh(this, 2, 0.15f, 0.14f, 5, cloud, 2, 0.42f, 1f, 0.43f);
        }};
        planet.localizedName = name == null || name.isEmpty() ? address : name;
        planet.orbitRadius = planet.orbitRadius + Mathf.randomSeed(seed, 2, 5) * 0.8f;
        if(!Vars.headless){
            planet.load();
        }

        return planet;
    }

    static Planet createMatchedPlanet(String key, PlanetInfo info, Host host, Planet real, int idx){
        if(real == null){
            return null;
        }else if(real.grid != null && real.sectors.size != 0){
            int seed = key.hashCode();
            final PlanetInfo finfo = info;
            final Planet freal = real;
            final int fseed = seed;
            final Planet frealPlanet = real;
            final int fidx = idx;

            Planet planet = new Planet("srv-" + Integer.toHexString(Math.abs(key.hashCode())) + "-" + real.name, Planets.sun, real.radius, real.grid.size){
                {
                    localizedName = finfo.localized.isEmpty() ? freal.localizedName : finfo.localized;
                    iconColor = freal.iconColor;
                    icon = freal.icon;
                    hasAtmosphere = freal.hasAtmosphere;
                    atmosphereColor = freal.atmosphereColor;
                    atmosphereRadIn = freal.atmosphereRadIn;
                    atmosphereRadOut = freal.atmosphereRadOut;
                    updateLighting = freal.updateLighting;
                    solarSystem = freal.solarSystem;
                    generator = freal.generator;
                    camRadius = freal.camRadius;
                    clipRadius = freal.clipRadius;
                    minZoom = freal.minZoom;
                    maxZoom = freal.maxZoom;
                    rotateTime = freal.rotateTime;
                    tidalLock = freal.tidalLock;
                    drawOrbit = true;
                    orbitOffset = Mathf.randomSeed(fseed, 360f);
                    meshLoader = () -> frealPlanet.mesh != null ? frealPlanet.mesh : frealPlanet.meshLoader.get();
                    cloudMeshLoader = () -> frealPlanet.cloudMeshLoader.get();
                    gridMeshLoader = () -> frealPlanet.gridMeshLoader.get();
                    //spread clones of the same campaign planet along the orbit
                    orbitRadius = freal.orbitRadius + fidx * 0.8f;
                    orbitTime = freal.orbitTime;
                }
            };

            SecState state = new SecState();
            state.info = info;
            fillSet(state.open, info.open, planet.sectors.size);
            fillSet(state.bases, info.bases, planet.sectors.size);
            fillSet(state.playing, info.playing, planet.sectors.size);
            states.put(planet, state);
            if(!Vars.headless){
                planet.load();
            }

            return planet;
        }else{
            return real.sectors.size <= 1 ? createMatchedGridlessPlanet(key, info, real, idx) : null;
        }
    }

    static Planet createMatchedGridlessPlanet(String key, PlanetInfo info, Planet real, int idx){
        int seed = key.hashCode();
        final PlanetInfo finfo = info;
        final Planet freal = real;
        final int fseed = seed;
        final Planet frealPlanet = real;
        final int fidx = idx;

        Planet planet = new Planet("srv-" + Integer.toHexString(Math.abs(key.hashCode())) + "-" + real.name, Planets.sun, real.radius){{
            localizedName = finfo.localized.isEmpty() ? freal.localizedName : finfo.localized;
            iconColor = freal.iconColor;
            icon = freal.icon;
            hasAtmosphere = freal.hasAtmosphere;
            atmosphereColor = freal.atmosphereColor;
            atmosphereRadIn = freal.atmosphereRadIn;
            atmosphereRadOut = freal.atmosphereRadOut;
            updateLighting = freal.updateLighting;
            solarSystem = freal.solarSystem;
            generator = freal.generator;
            camRadius = freal.camRadius;
            clipRadius = freal.clipRadius;
            minZoom = freal.minZoom;
            maxZoom = freal.maxZoom;
            rotateTime = freal.rotateTime;
            tidalLock = freal.tidalLock;
            drawOrbit = true;
            orbitOffset = Mathf.randomSeed(fseed, 360f);
            meshLoader = () -> frealPlanet.mesh != null ? frealPlanet.mesh : frealPlanet.meshLoader.get();
            cloudMeshLoader = () -> frealPlanet.cloudMeshLoader.get();
            orbitRadius = freal.orbitRadius + fidx * 0.8f;
            orbitTime = freal.orbitTime;
        }};

        SecState state = new SecState();
        state.info = info;
        state.open.add(0);
        fillSet(state.bases, info.bases, 1);
        fillSet(state.playing, info.playing, 1);
        states.put(planet, state);
        if(!Vars.headless){
            planet.load();
        }

        return planet;
    }

    static void fillSet(IntSet out, IntSet from, int max){
        from.each(id -> {
            if(id >= 0 && id < max){
                out.add(id);
            }
        });
    }

    public static boolean isServerPlanet(Planet planet){
        return planets.containsValue(planet, true);
    }

    public static Seq<Planet> all(){
        return planets.values().toSeq();
    }

    @Nullable
    public static Host hostOf(Planet planet){
        return hosts.get(planet, () -> null);
    }

    @Nullable
    public static String sourceName(Planet planet){
        SecState st = states.get(planet);
        return st == null ? null : st.info.name;
    }

    @Nullable
    public static Planet sourcePlanet(Planet planet){
        String name = sourceName(planet);
        return name == null ? null : Vars.content.getByName(ContentType.planet, name);
    }

    @Nullable
    public static SecState stateOf(Planet planet){
        return states.get(planet);
    }

    public static boolean isOpen(Planet planet, int sectorId){
        SecState st = states.get(planet);
        return st != null && st.open.contains(sectorId);
    }

    public static boolean hasBase(Planet planet, int sectorId){
        SecState st = states.get(planet);
        return st != null && st.bases.contains(sectorId);
    }

    public static boolean isPlaying(Planet planet, int sectorId){
        SecState st = states.get(planet);
        return st != null && st.playing.contains(sectorId);
    }

    public static void connect(Planet planet, int sectorId){
        String target = planet.name.startsWith("srv-") && sourceName(planet) != null ? sourceName(planet) + ":" + sectorId : "";
        connect(planet, target);
    }

    public static void connect(Planet planet){
        connect(planet, "");
    }

    static void connect(Planet planet, String sectorName){
        Host host = hosts.get(planet, () -> null);
        if(host == null){
            return;
        }
        if(Vars.player.name.trim().isEmpty()){
            Vars.ui.showInfo("@noname");
            return;
        }

        String hostKey = host.address + ":" + host.port;
        if(Vars.net.client()){
            //already connected to this host: just ask it to move us to the chosen sector
            if(sameHost(lastConnected, hostKey)){
                if(!sectorName.isEmpty()){
                    Call.requestSectorLaunch(sectorName);
                }
                return;
            }

            //connected to a different server: disconnect first
            Vars.net.disconnect();
        }

        pendingSector = sectorName;
        planetAfterJoin = true;
        Vars.ui.planet.hide();
        Vars.ui.join.connect(host.address, host.port);
    }

    static boolean sameHost(String a, String b){
        return stripSlash(a).equalsIgnoreCase(stripSlash(b));
    }

    static String stripSlash(String s){
        return s == null ? "" : s.startsWith("/") ? s.substring(1) : s;
    }

    /** Per-planet sector state of a remote host's campaign. */
    public static class SecState{
        public PlanetInfo info;
        public IntSet open = new IntSet();
        public IntSet bases = new IntSet();
        public IntSet playing = new IntSet();

        public int openCount(){
            return open.size;
        }
    }
}
