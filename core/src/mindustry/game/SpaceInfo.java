package mindustry.game;

import arc.*;
import arc.func.Boolf;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.annotations.Annotations.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.type.*;

/** Space info protocol: describes the host's campaign planets for discovery pings and clients.
 * The data string format is:
 * name|localized|color|sectorCount|openSectorIds|baseSectorIds|playingSectorIds
 * with multiple planets separated by ';'. */
public class SpaceInfo{
    public static ObjectMap<String, PlanetInfo> serverPlanets = new ObjectMap<>();
    /** Planet data string, built on the main thread and read by discovery pings (netty threads). */
    private static volatile String cachedPlanetData = "";

    public static void init(){
        Events.on(PlayerJoin.class, e -> Core.app.post(SpaceInfo::sendToAll));
        //discovery pings can arrive at any time; keep the cache fresh even without party syncs
        Timer.schedule(() -> {
            if(Vars.net.server()){
                Core.app.post(SpaceInfo::buildPlanetData);
            }
        }, 5f, 3f);
    }

    public static boolean isLocked(Sector sector){
        return sector.preset != null && sector.preset.requireUnlock && sector.preset.locked() && !sector.hasBase() && sector.preset.techNode != null;
    }

    public static boolean isLaunchable(Sector sector){
        if(isLocked(sector)){
            return false;
        }else if(sector.hasBase()){
            return true;
        }else{
            return sector.preset != null ? !sector.preset.locked() : sector.planet.allowLaunchToNumbered && sector.near().contains(Sector::hasBase);
        }
    }

    static String idList(Planet planet, Boolf<Sector> pred){
        StringBuilder str = new StringBuilder();

        for(Sector sec : planet.sectors){
            if(pred.get(sec)){
                if(str.length() > 0){
                    str.append(",");
                }
                str.append(sec.id);
            }
        }

        return str.toString();
    }

    static String playingList(Planet planet){
        StringBuilder str = new StringBuilder();

        for(MultiWorld.Instance inst : MultiWorld.instances){
            if(inst.sector != null && inst.sector.planet == planet){
                if(str.length() > 0){
                    str.append(",");
                }
                str.append(inst.sector.id);
            }
        }

        return str.toString();
    }

    public static void sendToAll(){
        if(Vars.net.server()){
            Call.syncSpaceInfo(buildPlanetData());
        }
    }

    /** Rebuilds the cached planet data string. Must be called on the main thread
     * (iterates ObjectMaps, which are not thread-safe). */
    public static String buildPlanetData(){
        return cachedPlanetData = computePlanetData();
    }

    /** @return the last cached planet data string; safe to call from any thread. */
    public static String planetDataForPing(){
        return cachedPlanetData;
    }

    private static String computePlanetData(){
        //snapshot playerSectors first: PartySystem.playerSectors may be mutated
        //by other worlds being activated while we iterate
        Seq<Integer> sids = new Seq<>();
        Seq<String> ssecs = new Seq<>();
        PartySystem.playerSectors.each((id, secName) -> {
            sids.add(id);
            ssecs.add(secName);
        });

        ObjectMap<String, Planet> current = new ObjectMap<>();
        ObjectMap<String, String> owners = new ObjectMap<>();

        for(int i = 0; i < sids.size; i++){
            int playerId = sids.get(i);
            Sector sec = PartySystem.sectorFromName(ssecs.get(i));
            Player pl = Groups.player.getByID(playerId);
            if(sec != null && pl != null && sec.planet.parent != null && sec.planet.sectors.size != 0){
                current.put(sec.planet.name, sec.planet);
                String prev = owners.get(sec.planet.name, "");
                if(prev.isEmpty() || PartySystem.isMaster(playerId)){
                    owners.put(sec.planet.name, pl.coloredName());
                }
            }
        }

        StringBuilder sb = new StringBuilder();

        for(Planet planet : current.values()){
            if(sb.length() > 0){
                sb.append(";");
            }

            sb.append(planet.name)
                .append("|")
                .append(owners.get(planet.name, planet.localizedName))
                .append("|")
                .append(planet.iconColor.toString())
                .append("|")
                .append(planet.sectors.size)
                .append("|")
                .append(idList(planet, SpaceInfo::isLaunchable))
                .append("|")
                .append(idList(planet, Sector::hasBase))
                .append("|")
                .append(playingList(planet));
        }

        return sb.toString();
    }

    public static Seq<PlanetInfo> parsePlanetData(String data){
        Seq<PlanetInfo> out = new Seq<>();
        if(data == null || data.isEmpty()){
            return out;
        }
        try{
            for(String entry : data.split(";")){
                PlanetInfo info = parsePlanetEntry(entry);
                if(info != null){
                    out.add(info);
                }
            }
        }catch(Throwable t){
            Log.err("[space] failed to parse space info", t);
        }
        return out;
    }

    static PlanetInfo parsePlanetEntry(String entry){
        String[] parts = entry.split("\\|");
        if(parts.length < 4){
            return null;
        }
        PlanetInfo info = new PlanetInfo();
        info.name = parts[0];
        info.localized = parts[1];
        info.color = parts[2];
        try{
            info.sectors = Integer.parseInt(parts[3]);
        }catch(Throwable t){
            info.sectors = 0;
        }

        if(parts.length > 4 && !parts[4].isEmpty()){
            for(String tok : parts[4].split(",")){
                try{
                    info.open.add(Integer.parseInt(tok.trim()));
                }catch(Throwable t){
                    Log.err("[space] bad open sector id: " + tok);
                }
            }
        }

        if(parts.length > 5 && !parts[5].isEmpty()){
            for(String tok : parts[5].split(",")){
                try{
                    info.bases.add(Integer.parseInt(tok.trim()));
                }catch(Throwable t){
                    Log.err("[space] bad base sector id: " + tok);
                }
            }
        }

        if(parts.length > 6 && !parts[6].isEmpty()){
            for(String tok : parts[6].split(",")){
                try{
                    info.playing.add(Integer.parseInt(tok.trim()));
                }catch(Throwable t){
                    Log.err("[space] bad playing sector id: " + tok);
                }
            }
        }

        return info;
    }

    @Remote(targets = Loc.server)
    public static void syncSpaceInfo(String data){
        if(Vars.net.client() && data != null){
            serverPlanets.clear();

            for(PlanetInfo info : parsePlanetData(data)){
                serverPlanets.put(info.name, info);
            }

            Events.fire(new SpaceInfoEvent());
        }
    }

    public static class PlanetInfo{
        public String name;
        public String localized;
        public String color;
        public int sectors;
        public IntSet open = new IntSet();
        public IntSet bases = new IntSet();
        public IntSet playing = new IntSet();
    }

    public static class SpaceInfoEvent{
    }
}
