package mindustry.ui.dialogs;

import arc.*;
import arc.assets.loaders.TextureLoader.*;
import arc.func.*;
import arc.graphics.*;
import arc.graphics.Texture.*;
import arc.graphics.g2d.*;
import arc.graphics.gl.*;
import arc.input.*;
import arc.math.*;
import arc.math.geom.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.style.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.content.*;
import mindustry.content.TechTree.*;
import mindustry.core.*;
import mindustry.ctype.*;
import mindustry.game.EventType.*;
import mindustry.game.Objectives.*;
import mindustry.game.SectorInfo.*;
import mindustry.game.*;
import mindustry.game.SpacePlanets.SecState;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.graphics.g3d.PlanetGrid.*;
import mindustry.graphics.g3d.*;
import mindustry.input.*;
import mindustry.io.*;
import mindustry.maps.*;
import mindustry.type.*;
import mindustry.type.Planet.*;
import mindustry.ui.*;
import mindustry.world.blocks.storage.*;
import mindustry.world.blocks.storage.CoreBlock.*;

import static arc.Core.*;
import static mindustry.Vars.*;
import static mindustry.graphics.g3d.PlanetRenderer.*;
import static mindustry.ui.dialogs.PlanetDialog.Mode.*;

public class PlanetDialog extends BaseDialog implements PlanetInterfaceRenderer{
    //if true, enables launching anywhere for testing
    public static boolean debugSelect = false, debugSectorAttackEdit, debugShowNumbers = false;
    public static float sectorShowDuration = 60f * 2.4f;

    public final FrameBuffer buffer = new FrameBuffer(2, 2, true);
    public final LaunchLoadoutDialog loadouts = new LaunchLoadoutDialog();
    public final PlanetRenderer planets = renderer.planets;

    public PlanetParams state = new PlanetParams();
    public float zoom = 1f;
    public @Nullable Sector selected, hovered, launchSector;
    /** Must not be null in planet launch mode. */
    public @Nullable Seq<Planet> launchCandidates;
    public Mode mode = look;
    public boolean launching;
    public Cons<Sector> listener = s -> {};

    public Seq<Sector> newPresets = new Seq<>();
    public float presetShow = 0f;
    public boolean showed = false, sectorsShown;
    public String searchText = "";
    /** True when the dialog was opened as the "Space" menu (planets + server planets, nickname row). */
    public boolean spaceMode = false;
    /** Countdown to the next LAN re-discovery while the dialog is open (seconds). */
    float discoverTimer = 0f;

    public Table sectorTop = new Table(), notifs = new Table(), expandTable = new Table();
    public Label hoverLabel = new Label("");

    private Texture[] planetTextures;
    private Element mainView;
    private SectorSelectDialog selectDialog = new SectorSelectDialog();
    private ScrollPane planetListPane;
    private Table planetListTable;

    public PlanetDialog(){
        super("", Styles.fullDialog);

        state.renderer = this;
        state.drawUi = true;

        shouldPause = true;
        state.planet = content.getByName(ContentType.planet, Core.settings.getString("lastplanet", "serpulo"));
        if(state.planet == null) state.planet = Planets.serpulo;

        clampZoom();

        addListener(new InputListener(){
            @Override
            public boolean keyDown(InputEvent event, KeyCode key){
                if(event.targetActor == PlanetDialog.this && (key == KeyCode.escape || key == KeyCode.back || key == Binding.planetMap.value.key)){
                    if(showing() && newPresets.size > 1){
                        //clear all except first, which is the last sector.
                        newPresets.truncate(1);
                    }else if(selected != null){
                        selectSector(null);
                    }else{
                        Core.app.post(() -> hide());
                    }
                    return true;
                }
                return false;
            }
        });

        hoverLabel.setStyle(Styles.outlineLabel);
        hoverLabel.setAlignment(Align.center);

        rebuildButtons();

        onResize(this::rebuildButtons);

        dragged((cx, cy) -> {
            //no multitouch drag
            if(Core.input.getTouches() > 1) return;

            if(showing() && newPresets.peek() != state.planet.getLastSector()) return;

            newPresets.clear();

            Vec3 pos = state.camPos;

            float upV = pos.angle(Vec3.Y);
            float xscale = 9f, yscale = 10f;
            float margin = 1;

            //scale X speed depending on polar coordinate
            float speed = 1f - Math.abs(upV - 90) / 90f;

            pos.rotate(state.camUp, cx / xscale * speed);

            //prevent user from scrolling all the way up and glitching it out
            float amount = cy / yscale;
            amount = Mathf.clamp(upV + amount, margin, 180f - margin) - upV;

            pos.rotate(Tmp.v31.set(state.camUp).rotate(state.camDir, 90), amount);
        });

        addListener(new InputListener(){
            @Override
            public boolean scrolled(InputEvent event, float x, float y, float amountX, float amountY){
                if(event.targetActor == PlanetDialog.this){
                    zoom = Mathf.clamp(zoom + amountY / 10f, state.planet.minZoom, state.planet.maxZoom);
                }
                return true;
            }
        });

        addCaptureListener(new ElementGestureListener(){
            float lastZoom = -1f;

            @Override
            public void zoom(InputEvent event, float initialDistance, float distance){
                if(lastZoom < 0){
                    lastZoom = zoom;
                }

                zoom = (Mathf.clamp(initialDistance / distance * lastZoom, state.planet.minZoom, state.planet.maxZoom));
            }

            @Override
            public void touchUp(InputEvent event, float x, float y, int pointer, KeyCode button){
                lastZoom = zoom;
            }

            @Override
            public void tap(InputEvent event, float x, float y, int count, KeyCode button){
                var hovered = getHoverPlanet(x, y);
                if(hovered != null){
                    var hit = scene.hit(x, y, true);
                    if(hit == mainView){
                        viewPlanet(hovered, false);
                        //server planets show a connect panel instead of sector info
                        if(SpacePlanets.isServerPlanet(hovered)){
                            updateSelected();
                        }
                    }
                }
            }
        });

        shown(this::setup);

        //show selection of Erekir/Serpulo campaign if the user has no bases, and hasn't selected yet (essentially a "have they played campaign before" check)
        shown(() -> {
            if(spaceMode) return;
            if(!settings.getBool("campaignselect") && !content.planets().contains(p -> p.sectors.contains(Sector::hasBase))){
                var diag = new BaseDialog("@campaign.select");

                Planet[] selected = {null};
                var group = new ButtonGroup<>();
                group.setMinCheckCount(0);
                state.planet = Planets.sun;
                Planet[] choices = {Planets.serpulo, Planets.erekir};
                int i = 0;
                for(var planet : choices){
                    TextureRegion tex = new TextureRegion(planetTextures[i]);

                    diag.cont.button(b -> {
                        b.top();
                        b.add(planet.localizedName).color(Pal.accent).style(Styles.outlineLabel);
                        b.row();
                        b.image(new TextureRegionDrawable(tex)).grow().scaling(Scaling.fit);
                    }, Styles.togglet, () -> selected[0] = planet).size(mobile ? 220f : 320f).group(group);
                    i ++;
                }

                diag.cont.row();
                diag.cont.label(() -> selected[0] == null ? "@campaign.none" : "@campaign." + selected[0].name).labelAlign(Align.center).style(Styles.outlineLabel).width(440f).wrap().colspan(2);

                diag.buttons.button("@ok", Icon.ok, () -> {
                    state.planet = selected[0];
                    lookAt(state.planet.getStartSector());
                    selectSector(state.planet.getStartSector());
                    settings.put("campaignselect", true);
                    diag.hide();
                }).size(300f, 64f).disabled(b -> selected[0] == null);

                app.post(diag::show);
            }else if(hadSerpuloRemaps && settings.getBoolOnce("serpulo-remaps-notice")){
                var diag = new BaseDialog("@campaign.rework.title");
                diag.cont.add("@campaign.rework.serpulo").labelAlign(Align.center).growX().wrap().maxWidth(500f);
                diag.buttons.button("@ok", Icon.ok, diag::hide).size(280f, 64f);

                app.post(diag::show);
            }
        });

        planetTextures = new Texture[2];
        String[] names = {"sprites/planets/serpulo.png", "sprites/planets/erekir.png"};
        for(int i = 0; i < names.length; i++){
            int fi = i;
            assets.load(names[i], Texture.class, new TextureParameter(){{
                minFilter = magFilter = TextureFilter.linear;
            }}).loaded = t -> planetTextures[fi] = t;
            assets.finishLoadingAsset(names[i]);
        }
    }

    /** Opens the dialog as the "Space" menu: the whole solar system with campaign
     * planets and LAN servers as planets, plus the nickname row on top. */
    public Dialog showSpace(){
        SpacePlanets.beginDiscovery();
        return showImpl(true);
    }

    /** show with no limitations, just as a map. */
    @Override
    public Dialog show(){
        SpacePlanets.beginDiscovery();
        return showImpl(false);
    }

    Dialog showImpl(boolean space){
        spaceMode = space;

        //clients can view the planet map just like the host
        //view current planet by default
        if(space){
            state.planet = Planets.sun;
            //top-down camera over the system
            state.camPos.set(0f, 4f, 1.2f);
        }else if(Vars.state.rules.sector != null){
            state.planet = Vars.state.rules.sector.planet;
            settings.put("lastplanet", state.planet.name);
        }

        if(!selectable(state.planet)){
            state.planet = Planets.serpulo;
        }
        if(state.planet == Planets.sun){
            state.otherCamPos = null;
        }

        rebuildButtons();
        mode = look;
        state.otherCamPos = null;
        selected = hovered = launchSector = null;
        launching = false;

        zoom = 1f;
        state.zoom = 1f;
        state.uiAlpha = 0f;
        launchSector = Vars.state.gameOver ? null : Vars.state.getSector();
        presetShow = 0f;
        showed = false;
        listener = s -> {};

        newPresets.clear();

        //announce new presets
        for(SectorPreset preset : content.sectors()){
            if(preset.unlocked() && preset.sector.preset == preset && !preset.alwaysUnlocked && !preset.sector.info.shown && preset.requireUnlock && !preset.sector.hasBase() && preset.planet == state.planet){
                newPresets.add(preset.sector);
                preset.sector.info.shown = true;
                preset.sector.saveInfo();
            }
        }

        if(newPresets.any()){
            newPresets.add(state.planet.getLastSector());
        }

        newPresets.reverse();
        updateSelected();

        if(state.planet.getLastSector() != null){
            lookAt(state.planet.getLastSector());
        }

        //the list content depends on the mode and on planets created by server discovery,
        //so it must be rebuilt on EVERY open - otherwise new servers stay invisible until
        //the dialog is closed and reopened again
        rebuildPlanetList();

        return super.show();
    }

    void rebuildButtons(){
        buttons.clearChildren();

        buttons.bottom();

        if(Core.graphics.isPortrait()){
            buttons.add(sectorTop).colspan(2).fillX().row();
            addBack();
            addTech();
            addParty();
        }else{
            addBack();
            buttons.add().growX();
            buttons.add(sectorTop).minWidth(230f);
            buttons.add().growX();
            addTech();
            addParty();
        }
    }

    void addBack(){
        buttons.button("@back", Icon.left, this::hide).size(200f, 54f).pad(2).bottom();
    }

    void addTech(){
        buttons.button("@techtree", Icon.tree, () -> ui.research.show()).size(200f, 54f).visible(() -> mode == look).pad(2).bottom();
    }

    void addParty(){
        buttons.button("@party", Icon.players, this::showPartyMenu).size(200f, 54f).visible(() -> mode == look).pad(2).bottom();
    }

    void showPartyMenu(){
        if(!net.active()){
            ui.showInfo("@party.local");
            return;
        }

        BaseDialog dialog = new BaseDialog("@party");
        dialog.addCloseButton();

        Table content = dialog.cont;
        content.update(() -> {
            if(!partyMenuDirty) return;
            partyMenuDirty = false;
            content.clearChildren();
            buildPartyTable(content);
            dialog.pack();
        });

        buildPartyTable(content);
        dialog.show();
    }

    /** Set by {@link #partyListener} whenever party data changes and open menus should refresh. */
    static boolean partyMenuDirty = false;
    static final Cons<PartyUpdateEvent> partyListener = e -> partyMenuDirty = true;
    static{
        Events.on(PartyUpdateEvent.class, partyListener);
    }

    void buildPartyTable(Table t){
        PartySystem.Party my = PartySystem.partyOf(player.id);

        t.margin(12f);
        t.defaults().pad(4f);

        if(my != null){
            t.add("@party.members").color(Pal.accent).left().row();

            for(int i = 0; i < my.members.size; i++){
                int id = my.members.get(i);
                Player member = Groups.player.getByID(id);
                String name = member == null ? "[lightgray]?[]" : member.name;
                boolean master = my.master == id;
                boolean invis = my.invisible.contains(id);

                t.table(row -> {
                    //master is marked with an underline, like requested
                    if(master){
                        row.table(u -> {
                            u.add(name).left();
                            u.row();
                            u.image().color(Pal.accent).growX().height(2f);
                        }).left();
                    }else{
                        row.add(name).left();
                    }
                    row.add(master ? "@party.master" : "@party.slave").color(Color.lightGray).padLeft(8f);
                    if(invis){
                        row.add("@party.invisible").color(Color.gray).padLeft(8f);
                    }
                    //show which sector this member is currently on
                    Sector psec = PartySystem.sectorFromName(PartySystem.playerSectors.get(id, ""));
                    if(psec != null){
                        String sname = psec.preset != null ? psec.preset.localizedName : psec.planet.localizedName + " #" + psec.id;
                        row.add("[lightgray]" + sname + "[]").padLeft(8f);
                    }
                }).fillX().left().row();
            }

            t.row();

            t.button("@party.leave", Icon.cancel, () -> {
                Call.leaveParty();
            }).size(200f, 44f).row();

            if(!PartySystem.isMaster(player.id)){
                t.button("@party.invisible", Icon.eyeOffSmall, Styles.fullTogglet, () -> {
                    Call.setPartyInvisible(!PartySystem.isInvisible(player.id));
                }).update(b -> b.setChecked(PartySystem.isInvisible(player.id))).size(200f, 44f).row();
            }else{
                t.add("@party.master.info").color(Color.gray).row();
            }
        }else{
            t.button("@party.create", Icon.add, () -> {
                Call.createParty();
            }).size(200f, 44f).row();

            t.add("@party.available").color(Pal.accent).left().row();

            if(PartySystem.parties.size == 0){
                t.add("@party.none").color(Color.gray).row();
            }

            for(PartySystem.Party p : PartySystem.parties.values()){
                Player master = Groups.player.getByID(p.master);
                String masterName = master == null ? "[lightgray]?[]" : master.name;

                t.table(row -> {
                    row.table(u -> {
                        u.add("#" + p.id + " [lightgray]-[] " + masterName).left();
                        u.row();
                        u.image().color(Pal.accent).growX().height(2f);
                    }).left();
                    row.add("(" + p.members.size + ")").color(Color.lightGray).padLeft(8f);
                    row.button("@party.join", () -> {
                        Call.joinParty(p.id);
                    }).size(100f, 36f).padLeft(8f);
                }).fillX().left().row();
            }
        }
    }

    public void showOverview(){
        //TODO implement later if necessary
        /*
        sectors.captured = Captured Sectors
        sectors.explored = Explored Sectors
        sectors.production.total = Total Production
        sectors.resources.total = Total Resources
         */
        var dialog = new BaseDialog("@overview");
        dialog.addCloseButton();

        dialog.add("@sectors.captured");
    }

    //TODO not fully implemented, cutscene needed
    public void showPlanetLaunch(Sector sector, Seq<Planet> launchCandidates, Cons<Sector> listener){
        selected = null;
        hovered = null;
        launching = false;
        this.listener = listener;
        this.launchCandidates = (launchCandidates == null ? sector.planet.launchCandidates : launchCandidates);
        launchSector = sector;

        //automatically select next planets;
        if(this.launchCandidates.size == 1){
            state.planet = this.launchCandidates.first();
            state.otherCamPos = sector.planet.position;
            state.otherCamAlpha = 0f;

            //unlock and highlight sector
            var destSec = state.planet.sectors.get(state.planet.startSector);
            var preset = destSec.preset;
            if(preset != null){
                preset.unlock();
            }
            selected = destSec;
        }

        //TODO pan over to correct planet

        //update view to sector
        zoom = 1f;
        state.zoom = 1f;
        state.uiAlpha = 0f;

        mode = planetLaunch;

        updateSelected();
        rebuildExpand();

        if(sectorTop != null){
            sectorTop.color.a = 0f;
        }

        super.show();
    }

    public void showSelect(Sector sector, Cons<Sector> listener){
        selected = null;
        hovered = null;
        launching = false;
        this.listener = listener;

        //update view to sector
        lookAt(sector);
        zoom = 1f;
        state.zoom = 1f;
        state.uiAlpha = 0f;
        state.otherCamPos = null;
        launchSector = sector;

        mode = select;

        super.show();
    }

    public void lookAt(Sector sector){
        if(sector.tile == Ptile.empty) return;

        //TODO should this even set `state.planet`? the other lookAt() doesn't, so...
        state.planet = sector.planet;
        sector.planet.lookAt(sector, state.camPos);

        clampZoom();
    }

    public void lookAt(Sector sector, float alpha){
        float len = state.camPos.len();
        state.camPos.slerp(sector.planet.lookAt(sector, Tmp.v33).setLength(len), alpha);
    }

    void clampZoom(){
        zoom = Mathf.clamp(zoom, state.planet.minZoom, state.planet.maxZoom);
    }

    boolean canSelect(Sector sector){
        //sectors on remote host planets are selectable only in look mode (to connect)
        if(SpacePlanets.isServerPlanet(sector.planet)){
            return mode == look;
        }else if(mode == select) return sector.hasBase() && launchSector != null && sector.planet == launchSector.planet;

        //sectors with addStartingItems = true can't be landed on, as they override the core and items of the interplanetary accelerator
        //at the moment, this is only true of Ground Zero in vanilla
        //TODO: maybe relax these restrictions and add better support for these sorts of "tutorial" starting sectors later
        if(mode == planetLaunch && (sector.hasBase() || (sector.preset != null && sector.preset.addStartingItems))) return false;

        if(sector.planet.generator == null) return false;

        if(sector.isShielded()) return false;

        if(sector.hasBase() || sector.id == sector.planet.startSector) return true;

        //preset sectors can only be selected once unlocked
        if(sector.preset != null && sector.preset.requireUnlock){
            TechNode node = sector.preset.techNode;
            return sector.preset.unlocked() || node == null || node.parent == null || (node.parent.content.unlocked() && (!(node.parent.content instanceof SectorPreset preset) || preset.sector.hasBase()));
        }

        return mode == planetLaunch ? sector.planet.generator.allowAcceleratorLanding(sector) : sector.planet.generator.allowLanding(sector);
    }

    @Nullable Sector findLauncher(Sector to){
        if(mode == planetLaunch || to.planet.generator == null) return launchSector;

        Sector actualLaunchSector = (launchSector != null && launchSector.planet == to.planet ? launchSector : null);

        Sector candidate = to.planet.generator.findLaunchCandidate(to, actualLaunchSector);
        return candidate == null && actualLaunchSector != null && (mode == planetLaunch || !actualLaunchSector.isAttacked()) ? actualLaunchSector : candidate;
    }

    boolean showing(){
        return newPresets.any();
    }

    @Override
    public void renderSectors(Planet planet){

        if(OS.hasProp("space.test")){
            Log.info("[pd] renderSectors planet=@ isStatePlanet=@ grid=@ uiAlpha=@ selected=@",
                planet.name, planet == state.planet, planet.grid != null, state.uiAlpha, selected == null ? "null" : selected.id);
        }

        if(state.uiAlpha > 0.01f){
            for(Sector sec : planet.sectors){
                if(sec == selected) continue;

                if(SpacePlanets.isServerPlanet(planet)){
                    //remote host planets: color by open/base state advertised by the server
                    if(SpacePlanets.isOpen(planet, sec.id)){
                        Color color = SpacePlanets.hasBase(planet, sec.id)
                        ? Tmp.c2.set(Team.sharded.color)
                        : Tmp.c2.set(Team.derelict.color).lerp(Color.white, Mathf.absin(Time.time, 10f, 1f));
                        planets.drawSelection(sec, Tmp.c1.set(color).mul(0.8f).a(state.uiAlpha), 0.026f, -0.001f);
                    }else{
                        planets.fill(sec, Tmp.c1.set(shadowColor).mul(1, 1, 1, state.uiAlpha), -0.001f);
                    }
                }else if(canSelect(sec) || sec.unlocked() || debugSelect){

                    Color color =
                    sec.hasBase() ? Tmp.c2.set(Team.sharded.color).lerp(Team.crux.color, sec.hasEnemyBase() ? 0.5f : 0f) :
                    sec.preset != null && sec.preset.requireUnlock ?
                        sec.preset.unlocked() ? Tmp.c2.set(Team.derelict.color).lerp(Color.white, Mathf.absin(Time.time, 10f, 1f)) :
                        Color.gray :
                    sec.hasEnemyBase() ? Team.crux.color :
                    null;

                    if(color != null){
                        var destColor = Tmp.c1.set(color).mul(0.8f).a(state.uiAlpha);
                        if(!sec.isCaptured() && sec.preset != null && sec.preset.showHidden){
                            planets.drawSpecialSelection(sec, destColor, 0.026f, -0.001f);
                        }else{
                            planets.drawSelection(sec, destColor, 0.026f, -0.001f);
                        }
                    }
                }else{
                    planets.fill(sec, Tmp.c1.set(shadowColor).mul(1, 1, 1, state.uiAlpha), -0.001f);
                }
            }
        }

        Sector localSector = localPlayerSector();
        Sector current = localSector != null && localSector.isBeingPlayed() && localSector.planet == state.planet ? localSector : null;

        if(current != null){
            planets.fill(current, hoverColor.write(Tmp.c1).mulA(state.uiAlpha), -0.001f);
        }

        //draw hover border
        if(hovered != null){
            planets.fill(hovered, hoverColor.write(Tmp.c1).mulA(state.uiAlpha), -0.003f);
            planets.drawBorders(hovered, borderColor, state.uiAlpha);
        }

        //draw selected borders
        if(selected != null){
            planets.drawSelection(selected, state.uiAlpha);
            planets.drawBorders(selected, borderColor, state.uiAlpha);
        }

        planets.batch.flush(Gl.triangles);
    }

    @Override
    public void renderOverProjections(Planet planet){
        Sector hoverOrSelect = hovered != null ? hovered : selected;
        Sector launchFrom = hoverOrSelect != null && !hoverOrSelect.hasBase() ? findLauncher(hoverOrSelect) : null;

        if(hoverOrSelect != null && !hoverOrSelect.hasBase() && launchFrom != null && hoverOrSelect != launchFrom && canSelect(hoverOrSelect)){
            planets.drawArcLine(planet, launchFrom.tile.v, hoverOrSelect.tile.v);
        }

        if(mode == planetLaunch && launchSector != null && selected != null && hovered == null){
            planets.drawArcLine(planet, launchSector.tile.v, selected.tile.v);
        }

        if(state.uiAlpha > 0.001f){
            for(Sector sec : planet.sectors){

                //draw shield arc
                if(sec.shieldTarget != null && !sec.isCaptured() && !sec.shieldTarget.isCaptured() && (planet.generator.allowLanding(sec) || planet.generator.allowLanding(sec.shieldTarget))){
                    planets.drawArcLine(planet, sec.tile.v, sec.shieldTarget.tile.v, Team.crux.color.write(Tmp.c2).a(state.uiAlpha), Tmp.c3.set(Tmp.c2).mulA(0.5f), 0.3f, 110f, 25, 0.006f);
                }

                if(sec.hasBase()){
                    //draw vulnerable sector attack arc
                    if(planet.campaignRules.sectorInvasion){
                        for(Sector enemy : sec.near()){
                            if(enemy.hasEnemyBase() && (enemy.preset == null || !enemy.preset.requireUnlock)){
                                planets.drawArcLine(planet, enemy.tile.v, sec.tile.v, Team.crux.color.write(Tmp.c2).a(state.uiAlpha), Color.clear, 0.24f, 110f, 25, 0.005f);
                            }
                        }
                    }

                    if(selected != null && selected != sec && selected.hasBase()){
                        //imports
                        if(sec.info.destination == selected && sec.info.anyExports()){
                            planets.drawArc(planet, sec.tile.v, selected.tile.v, Color.gray.write(Tmp.c2).a(state.uiAlpha), Pal.accent.write(Tmp.c3).a(state.uiAlpha), 0.4f, 90f, 25);
                        }
                        //exports
                        if(selected.info.destination == sec && selected.info.anyExports()){
                            planets.drawArc(planet, selected.tile.v, sec.tile.v, Pal.place.write(Tmp.c2).a(state.uiAlpha), Pal.accent.write(Tmp.c3).a(state.uiAlpha), 0.4f, 90f, 25);
                        }
                    }
                }
            }
        }
    }

    @Override
    public void renderProjections(Planet planet){
        float iw = 64f/4f;

        for(Sector sec : planet.sectors){
            if(sec != hovered){
                var preficon = sec.icon();
                var icon =
                    sec.isAttacked() ? Fonts.getLargeIcon("warning") :
                    !sec.hasBase() && sec.preset != null && ((sec.preset.requireUnlock && sec.preset.unlocked()) || (sec.preset.showHidden && mode == planetLaunch)) && preficon == null ?
                    (sec.preset != null && ((sec.preset.requireUnlock && sec.preset.unlocked()) || sec.preset.showHidden) ? sec.preset.uiIcon : Fonts.getLargeIcon("terrain")) :
                    sec.preset != null && sec.preset.requireUnlock && sec.preset.locked() && sec.preset.techNode != null && (sec.preset.techNode.parent == null || !sec.preset.techNode.parent.content.locked()) ? Fonts.getLargeIcon("lock") :
                    preficon;
                var color = sec.isAttacked() ? Team.sharded.color : Color.white;

                if(icon != null){
                    planets.drawPlane(sec, () -> {
                        //use white for content icons
                        Draw.color(preficon == icon && sec.info.contentIcon != null ? Color.white : color, state.uiAlpha);
                        Draw.rect(icon, 0, 0, iw, iw * icon.height / icon.width);
                    });
                }
            }

            if(debugShowNumbers && (sec.hasEnemyBase() || sec.preset != null)){
                planets.drawPlane(sec, () -> {
                    Fonts.outline.getData().setScale(0.5f);
                    Fonts.outline.setColor(sec.preset == null ? Color.scarlet : Color.white);

                    Fonts.outline.draw(sec.id + "", 0f, 0f, Align.center);
                    Fonts.outline.setColor(Color.white);
                    Fonts.outline.getData().setScale(1f);
                });
            }
        }

        Draw.reset();

        if(hovered != null && state.uiAlpha > 0.01f){
            planets.drawPlane(hovered, () -> {
                Draw.color(hovered.isAttacked() ? Pal.remove : Color.white, Pal.accent, Mathf.absin(5f, 1f));
                Draw.alpha(state.uiAlpha);

                var icon =
                    hovered.locked() && !canSelect(hovered) && hovered.planet.generator != null ? hovered.planet.generator.getLockedIcon(hovered) :
                    hovered.isAttacked() ? Fonts.getLargeIcon("warning") :
                    hovered.icon();

                if(icon != null){
                    Draw.rect(icon, 0, 0, iw, iw * icon.height / icon.width);
                }

                Draw.reset();
            });
        }

        Draw.reset();
    }

    boolean selectable(Planet planet){
        if(planet.removed) return false;
        if(mode == select) return planet == state.planet;
        if(mode == planetLaunch) return launchSector != null && (launchCandidates.contains(planet) || (planet == launchSector.planet && planet.allowSelfSectorLaunch));
        //in space mode, the system itself and LAN server planets are selectable
        if(spaceMode && mode == look && (planet == Planets.sun || SpacePlanets.isServerPlanet(planet))) return true;
        return (planet.alwaysUnlocked && planet.isLandable()) || planet.sectors.contains(Sector::hasBase) || debugSelect;
    }

    void setup(){
        searchText = "";
        zoom = state.zoom = 1f;
        state.uiAlpha = 1f;
        ui.minimapfrag.hide();

        clearChildren();

        margin(0f);

        stack(
        mainView = new Element(){
            {
                //add listener to the background rect, so it doesn't get unnecessary touch input
                addListener(new ElementGestureListener(){
                    @Override
                    public void tap(InputEvent event, float x, float y, int count, KeyCode button){
                        if(showing() || button != KeyCode.mouseLeft) return;

                        if(hovered != null && selected == hovered && count == 2 && canPlaySector(hovered)){
                            playSelected();
                        }

                        if(hovered != null && (canSelect(hovered) || debugSelect)){
                            selected = hovered;
                        }

                        if(selected != null){
                            updateSelected();
                        }
                    }

                    @Override
                    public void touchDown(InputEvent event, float x, float y, int pointer, KeyCode button){
                        super.touchDown(event, x, y, pointer, button);

                        var hovered = PlanetDialog.this.hovered;

                        if(debugSectorAttackEdit && hovered != null){
                            if(button == KeyCode.mouseRight){
                                if(input.shift()){
                                    hovered.generateEnemyBase = !hovered.generateEnemyBase;
                                }else{
                                    selectDialog.show(state.planet, result -> {
                                        for(var other : state.planet.sectors){
                                            if(other.preset == result){
                                                other.preset = null;
                                            }
                                        }
                                        hovered.preset = result;
                                    });
                                }
                            }
                        }
                    }
                });
            }

            @Override
            public void act(float delta){
                if(scene.getDialog() == PlanetDialog.this && (scene.getHoverElement() == null || !scene.getHoverElement().isDescendantOf(e -> e instanceof ScrollPane))){
                    scene.setScrollFocus(PlanetDialog.this);

                    if(debugSectorAttackEdit){
                        int timeShift = input.keyDown(KeyCode.rightBracket) ? 1 : input.keyDown(KeyCode.leftBracket) ? -1 : 0;
                        if(timeShift != 0){
                            universe.setSeconds(universe.secondsf() + timeShift * Time.delta * 2.5f);
                        }

                        if(input.keyTap(KeyCode.r)){
                            state.planet.reloadMeshAsync();
                        }
                    }

                    if(debugSectorAttackEdit && input.ctrl() && input.keyTap(KeyCode.s)){
                        try{
                            PlanetData data = new PlanetData();
                            IntSeq attack = new IntSeq();
                            for(var sector : state.planet.sectors){
                                if((sector.preset == null || !sector.preset.requireUnlock) && sector.generateEnemyBase){
                                    attack.add(sector.id);
                                }

                                if(sector.preset != null && sector.preset.requireUnlock){
                                    data.presets.put(sector.preset.name, sector.id);
                                }
                            }
                            Log.info("Saving sectors for @: @ presets, @ procedural attack sectors", state.planet.name, data.presets.size, attack.size);
                            data.attackSectors = attack.toArray();
                            files.local("planets/" + state.planet.name + ".json").writeString(JsonIO.write(data));

                            ui.showInfoFade("@editor.saved");
                        }catch(Exception e){
                            Log.err(e);
                        }
                    }
                }

                super.act(delta);
            }

            @Override
            public void draw(){
                planets.render(state);
            }
        },
        //info text
        new Table(t -> {
            t.touchable = Touchable.disabled;
            t.top();
            t.label(() ->
                mode == select ? "@sectors.select" :
                mode == planetLaunch ? "@sectors.launchselect" :
                ""
            ).style(Styles.outlineLabel).color(Pal.accent);
        }),
        buttons,

        //v15: the nickname/color editor that used to live here overlapped the planet list and
        //the bottom buttons in portrait mode; it moved to Settings -> Game.

        // planet selection
        new Table(t -> {
            t.top().left();
            planetListPane = new ScrollPane(null, Styles.smallPane);
            t.add(planetListPane).colspan(2).row();
            t.button("@campaign.difficulty", Icon.bookSmall, () -> {
                Vars.ui.campaignRules.show(state.planet);
            }).margin(12f).width(Math.min(208f, Core.graphics.getWidth() / Scl.scl(1f) / 2f + 8f)).height(40f).padTop(12f).visible(() -> state.planet.allowCampaignRules && mode != planetLaunch).row();
            t.button("@space.direct", Icon.add, this::showDirectConnect)
                .margin(12f).width(Math.min(208f, Core.graphics.getWidth() / Scl.scl(1f) / 2f + 8f)).height(40f).padTop(6f).visible(() -> spaceMode && mode == look).row();
            t.add().height(64f); //padding for close button
            planetListTable = new Table(Styles.black);
            planetListPane.setWidget(planetListTable);
            planetListPane.setScrollingDisabled(true, false);

            rebuildPlanetList();
        }).visible(() -> mode != select),

        new Table(c -> expandTable = c)).grow();
        rebuildExpand();
    }

    /** Manually connect to a server by address; it becomes a planet. */
    void showDirectConnect(){
        ui.showTextInput("@space.direct", "@hosts.add", "127.0.0.1", text -> {
            String[] parts = text.split(":");
            String ip = parts[0].trim();
            int pport = parts.length > 1 ? Strings.parseInt(parts[1].trim(), Vars.port) : Vars.port;
            SpacePlanets.addManual(ip, pport);
        });
    }

    /** Rebuilds the planet list panel: campaign planets grouped by star + server planets.
     * v12: button width adapts to narrow/portrait screens so the list never overflows. */
    public void rebuildPlanetList(){
        if(planetListTable == null) return;
        planetListTable.clear();

        //logical (UI-unit) screen width; on phones in portrait mode a fixed 200px button
        //could collide with the right-side UI, so clamp it to half the screen
        float listWidth = Math.min(200f, Math.max(120f, Core.graphics.getWidth() / Scl.scl(1f) / 2f));

        int starCount = 0;
        for(Planet star : content.planets()){
            //server planets live in their own section below, never in the star groups
            if(SpacePlanets.isServerPlanet(star)) continue;
            if(star.solarSystem != star || !content.planets().contains(p -> p.solarSystem == star && selectable(p))) continue;

            starCount++;
            if(starCount > 1) planetListTable.add(star.localizedName).padLeft(10f).padBottom(10f).padTop(10f).left().width(listWidth - 10f).row();
            Table planetTable = new Table();
            planetTable.margin(4f); //less padding
            planetListTable.add(planetTable).left().row();
            for(Planet planet : content.planets()){
                if(planet.solarSystem == star && selectable(planet) && !SpacePlanets.isServerPlanet(planet)){
                    Button planetButton = planetTable.button(planet.localizedName, Icon.icons.get(planet.icon + "Small", Icon.icons.get(planet.icon, Icon.commandRallySmall)), Styles.flatTogglet, () -> {
                        viewPlanet(planet, false);
                    }).width(listWidth).height(40).update(bb -> bb.setChecked(state.planet == planet)).with(w -> w.marginLeft(10f)).get();
                    planetButton.getChildren().get(1).setColor(planet.iconColor);
                    planetButton.setColor(planet.iconColor);
                    planetTable.background(Tex.pane).row();
                }
            }
        }

        //LAN servers as planets, in the same list (shown in both space and in-game look modes)
        if(mode == look){
            Seq<Planet> servers = SpacePlanets.all();
            if(servers.size > 0){
                planetListTable.add("@space.servers").color(Pal.accent).padLeft(10f).padBottom(10f).padTop(10f).left().width(listWidth - 10f).row();
                Table serverTable = new Table();
                serverTable.margin(4f);
                planetListTable.add(serverTable).left().row();
                for(Planet planet : servers){
                    Button planetButton = serverTable.button(planet.localizedName, Icon.icons.get(planet.icon + "Small", Icon.icons.get(planet.icon, Icon.commandRallySmall)), Styles.flatTogglet, () -> {
                        viewPlanet(planet, false);
                        updateSelected();
                    }).width(listWidth).height(40).update(bb -> bb.setChecked(state.planet == planet)).with(w -> w.marginLeft(10f)).get();
                    planetButton.getChildren().get(1).setColor(planet.iconColor);
                    planetButton.setColor(planet.iconColor);
                    serverTable.background(Tex.pane).row();
                }
            }
        }

        planetListTable.pack();
    }

    void rebuildExpand(){
        Table c = expandTable;
        c.clear();
        c.visible(() -> !(graphics.isPortrait() && mobile) && mode != planetLaunch);
        if(state.planet.sectors.contains(Sector::hasBase)){
            int attacked = state.planet.sectors.count(Sector::isAttacked);

            //sector notifications & search
            c.top().right();
            c.defaults().width(290f);

            c.button(bundle.get("sectorlist") +
            (attacked == 0 ? "" : "\n[red]⚠[lightgray] " + bundle.format("sectorlist.attacked", "[red]" + attacked + "[]")),
            Icon.downOpen, Styles.squareTogglet, () -> sectorsShown = !sectorsShown)
            .height(60f).checked(b -> {
                Image image = (Image)b.getCells().first().get();
                image.setDrawable(sectorsShown ? Icon.upOpen : Icon.downOpen);
                return sectorsShown;
            }).with(t -> t.left().margin(7f)).with(t -> t.getLabelCell().grow().left()).row();

            c.collapser(t -> {
                t.background(Styles.black8);

                notifs = t;
                rebuildList();
            }, false, () -> sectorsShown).padBottom(64f).row();
        }
    }

    void rebuildList(){
        if(notifs == null) return;

        notifs.clear();

        var all = state.planet.sectors.select(Sector::hasBase);
        all.sort(Structs.comps(Structs.comparingBool(s -> !s.isAttacked()), Structs.comparingInt(s -> s.save == null ? 0 : -(int)s.save.meta.timePlayed)));

        notifs.pane(p -> {
            Runnable[] readd = {null};

            p.table(s -> {
                s.image(Icon.zoom).padRight(4);
                s.field(searchText, t -> {
                    searchText = t;
                    readd[0].run();
                }).growX().height(50f);
            }).growX().row();

            Table con = p.table().growX().get();
            con.touchable = Touchable.enabled;

            readd[0] = () -> {
                con.clearChildren();
                for(Sector sec : all){
                    if(sec.hasBase() && (searchText.isEmpty() || sec.name().toLowerCase().contains(searchText.toLowerCase()))){
                        con.button(t -> {
                            t.marginRight(10f);
                            t.left();
                            t.defaults().growX();

                            t.table(head -> {
                                head.left().defaults();

                                if(sec.isAttacked()){
                                    head.image(Icon.warningSmall).update(i -> {
                                        i.color.set(Pal.accent).lerp(Pal.remove, Mathf.absin(Time.globalTime, 9f, 1f));
                                    }).padRight(4f);
                                }else if(sec.preset != null && sec.preset.requireUnlock){
                                    head.image(sec.preset.uiIcon).size(iconSmall).padRight(4f);
                                }

                                String ic = sec.iconChar() == null ? "" : sec.iconChar() + " ";

                                head.add(ic + sec.name()).growX().wrap(true);
                            }).growX().row();

                            if(sec.isAttacked()){
                                addSurvivedInfo(sec, t, true);
                            }
                        }, Styles.underlineb, () -> {
                            lookAt(sec);
                            selected = sec;
                            updateSelected();
                        }).margin(8f).marginLeft(13f).marginBottom(6f).marginTop(6f).padBottom(3f).padTop(3f).growX().checked(b -> selected == sec).row();
                        //for resources: .tooltip(sec.info.resources.toString("", u -> u.emoji()))
                    }
                }

                if(con.getChildren().isEmpty()){
                    con.add("@none.found").pad(10f);
                }
            };

            readd[0].run();
        }).grow().scrollX(false);
    }

    public Planet getHoverPlanet(float mouseX, float mouseY){
        Planet hoverPlanet = null;
        float nearest = Float.POSITIVE_INFINITY;

        Seq<Planet> check = content.planets().copy();
        check.addAll(SpacePlanets.all());

        for(Planet planet : check){
            Ray r = planets.cam.getPickRay(mouseX, mouseY);

            // get planet we're hovering over
            Vec3 intersect = planet.intersect(r, outlineRad * planet.radius);

            if(intersect != null && selectable(planet) && intersect.dst(r.origin) < nearest){
                nearest = intersect.dst(r.origin);
                hoverPlanet = planet;
            }
        }

        return hoverPlanet;
    }

    public void viewPlanet(Planet planet, boolean pan){
        if(state.planet != planet){
            selected = null;
            if(pan){
                state.otherCamPos = state.planet.position;
                state.otherCamAlpha = 0;
            }
            newPresets.clear();
            state.planet = planet;

            clampZoom();

            selected = null;
            updateSelected();
            rebuildExpand();
            settings.put("lastplanet", planet.name);
        }
    }

    @Override
    public void draw(){
        boolean doBuffer = color.a < 0.99f;

        if(doBuffer){
            buffer.resize(Core.graphics.getWidth(), Core.graphics.getHeight());
            buffer.begin(Color.clear);
        }

        super.draw();

        if(doBuffer){
            buffer.end();

            Draw.color(color);
            Draw.rect(Draw.wrap(buffer.getTexture()), width/2f, height/2f, width, -height);
            Draw.color();
        }
    }

    @Override
    public void hide(){
        super.hide();
        spaceMode = false;
    }

    @Override
    public void act(float delta){
        super.act(delta);

        //re-run LAN discovery periodically while the dialog is open, so newly found
        //servers appear as planets without closing and reopening the menu.
        //NOTE: no mode check here - selecting a sector switches the mode and previously
        //stopped the refresh (servers only appeared after reopening the dialog).
        if(isShown()){
            discoverTimer -= delta;
            if(discoverTimer <= 0f){
                discoverTimer = 5f;
                SpacePlanets.beginDiscovery();
            }
        }else{
            discoverTimer = 0f;
        }

        //update lerp
        if(state.otherCamPos != null){
            state.otherCamAlpha = Mathf.lerpDelta(state.otherCamAlpha, 1f, 0.05f);
            state.camPos.set(0f, camLength, 0.1f);

            if(Mathf.equal(state.otherCamAlpha, 1f, 0.01f)){
                //TODO change zoom too
                state.camPos.set(Tmp.v31.set(state.otherCamPos).slerp(state.planet.position, state.otherCamAlpha).add(state.camPos).sub(state.planet.position));

                state.otherCamPos = null;
                //announce new sector
                if(!state.planet.sectors.isEmpty()){
                    newPresets.add(state.planet.sectors.get(state.planet.startSector));
                }

            }
        }

        //fade in sector dialog after panning
        if(sectorTop != null && state.otherCamPos == null){
            sectorTop.color.a = Mathf.lerpDelta(sectorTop.color.a, 1f, 0.1f);
        }

        if(hovered != null && state.planet.hasGrid()){
            addChild(hoverLabel);
            hoverLabel.toFront();
            hoverLabel.touchable = Touchable.disabled;
            hoverLabel.color.a = state.uiAlpha;

            Vec3 pos = hovered.planet.project(hovered, planets.cam, Tmp.v31);
            hoverLabel.setPosition(pos.x - Core.scene.marginLeft, pos.y - Core.scene.marginBottom, Align.center);

            hoverLabel.getText().setLength(0);
            if(hovered != null){
                StringBuilder tx = hoverLabel.getText();
                if(!canSelect(hovered)){
                    if(!(hovered.preset == null && !hovered.planet.allowLaunchToNumbered)){
                        if(mode == planetLaunch){
                            tx.append("[gray]").append(Iconc.cancel);
                        }else if(hovered.planet.generator != null && mode != select){
                            hovered.planet.generator.getLockedText(hovered, tx);
                        }
                    }
                }else{
                    tx.append("[accent][[ [white]").append(hovered.name()).append("[accent] ]");
                }
            }
            hoverLabel.invalidateHierarchy();
        }else{
            hoverLabel.remove();
        }

        if(launching && selected != null){
            lookAt(selected, 0.1f);
        }

        if(showing()){
            Sector to = newPresets.peek();

            presetShow += Time.delta;

            lookAt(to, 0.11f);
            zoom = 0.75f;

            if(presetShow >= 20f && !showed && newPresets.size > 1){
                showed = true;
                ui.announce(Iconc.lockOpen + " [accent]" + to.name(), 2f);
            }

            if(presetShow > sectorShowDuration){
                newPresets.pop();
                showed = false;
                presetShow = 0f;
            }
        }

        if(state.planet.hasGrid()){
            hovered = Core.scene.getDialog() == this ? state.planet.getSector(planets.cam.getMouseRay(), PlanetRenderer.outlineRad * state.planet.radius) : null;
        }else if(state.planet.isLandable()){
            boolean wasNull = selected == null;
            //always have the first sector selected.
            //TODO better support for multiple sectors in gridless planets?
            hovered = selected = state.planet.sectors.first();

            //autoshow
            if(wasNull){
                updateSelected();
            }
        }else{
            hovered = selected = null;
        }

        state.zoom = Mathf.lerpDelta(state.zoom, zoom, 0.4f);
        state.uiAlpha = Mathf.lerpDelta(state.uiAlpha, Mathf.num(state.zoom < 1.9f), 0.1f);
    }

    void displayItems(Table c, ObjectMap<Item, ExportStat> stats, String name){
        displayItems(c, stats, name, t -> {});
    }

    void displayItems(Table c, ObjectMap<Item, ExportStat> stats, String name, Cons<Table> builder){
        Table t = new Table().left();

        int i = 0;
        for(var item : content.items()){
            var stat = stats.get(item);
            if(stat == null) continue;
            int total = (int)(stat.mean * 60);
            if(total > 1){
                t.image(item.uiIcon).padRight(3);
                t.add(UI.formatAmount(total) + " " + Core.bundle.get("unit.perminute")).color(Color.lightGray).padRight(3);
                if(++i % 3 == 0){
                    t.row();
                }
            }
        }

        if(t.getChildren().any()){
            c.defaults().left();
            c.add(name).row();
            builder.get(c);
            c.add(t).padLeft(10f).row();
        }
    }

    void showStats(Sector sector){
        BaseDialog dialog = new BaseDialog(sector.name());

        dialog.cont.pane(c -> {
            c.defaults().padBottom(5);

            if(sector.preset != null && sector.preset.description != null){
                c.add(sector.preset.displayDescription()).width(420f).wrap().left().row();
            }

            c.add(Core.bundle.get("sectors.time") + " [accent]" + sector.save.getPlayTime()).left().row();

            if(sector.info.attempts > 0){
                c.add(Core.bundle.get("sectors.attempts") + " [accent]" + sector.info.attempts).left().row();
            }

            if(sector.info.waves && sector.hasBase()){
                c.add(Core.bundle.get("sectors.wave") + " [accent]" + sector.info.wave).left().row();
            }

            if(sector.isAttacked() || !sector.hasBase()){
                c.add(Core.bundle.get("sectors.threat") + " [accent]" + sector.displayThreat()).left().row();
            }

            if(sector.save != null && sector.info.resources.any()){
                c.add("@sectors.resources").left().row();
                c.table(t -> {
                    for(UnlockableContent uc : sector.info.resources){
                        if(uc == null) continue;
                        t.image(uc.uiIcon).scaling(Scaling.fit).padRight(3).size(iconSmall);
                    }
                }).padLeft(10f).left().row();
            }

            boolean lockdown = sector.isAttacked() && !sector.isBeingPlayed();

            if(lockdown){
                c.add(UI.formatIcons(bundle.get("sector.lockdown"))).wrap().fillX().padBottom(10f).row();
            }

            //production
            displayItems(c, sector.info.production, "@sectors.production");

            //export
            displayItems(c, sector.info.export, "@sectors.export", t -> {
                if(sector.info.destination != null && sector.info.destination.hasBase()){
                    String ic = sector.info.destination.iconChar();
                    t.add(Iconc.rightOpen + " " + (ic == null || ic.isEmpty() ? "" : ic + " ") + sector.info.destination.name()).padLeft(10f).row();
                }
            });

            //import
            if(sector.hasBase()){
                displayItems(c, sector.info.imports, "@sectors.import", t -> {
                    sector.info.eachImport(sector.planet, other -> {
                        String ic = other.iconChar();
                        t.add(Iconc.rightOpen + " " + (ic == null || ic.isEmpty() ? "" : ic + " ") + other.name()).padLeft(10f).row();
                    });
                });
            }

            ItemSeq items = sector.items();

            //stored resources
            if(sector.hasBase() && items.total > 0){

                c.add("@sectors.stored").left().row();
                c.table(t -> {
                    t.left();

                    t.table(res -> {

                        int i = 0;
                        for(ItemStack stack : items){
                            res.image(stack.item.uiIcon).padRight(3);
                            res.add(UI.formatAmount(Math.max(stack.amount, 0))).color(Color.lightGray);
                            if(++i % 4 == 0){
                                res.row();
                            }
                        }
                    }).padLeft(10f);
                }).left().row();
            }
        });

        dialog.addCloseButton();

        if(sector.hasBase()){
            dialog.buttons.button("@sector.abandon", Icon.cancel, () -> abandonSectorConfirm(sector, dialog::hide));
        }

        dialog.show();
    }

    public void abandonSectorConfirm(Sector sector, Runnable listener){
        ui.showConfirm("@sector.abandon.confirm", () -> {
            if(listener != null) listener.run();

            //multiworld: "being played" by a background instance does not mean the LOCAL
            //player is there; killing local cores would destroy the wrong sector's world.
            if(Vars.state.isGame() && Vars.state.getSector() == sector){
                hide();
                //after dialog is hidden
                Time.runTask(7f, () -> {
                    //force game over in a more dramatic fashion
                    for(var core : player.team().cores().copy()){
                        core.kill();
                    }
                });
            }else{
                //shut down the background world (if any) and wipe its save so the next
                //launch starts from scratch
                MultiWorld.abandonSector(sector);
                sector.info.items.clear();
                sector.info.hasCore = false;
                sector.info.production.clear();
                sector.saveInfo();
            }
            updateSelected();
            rebuildList();
        });
    }

    void addSurvivedInfo(Sector sector, Table table, boolean wrap){
        if(!wrap){
            table.add("@sectors.underattack").wrapLabel(wrap).row();
        }
    }

    public void selectSector(Sector sector){
        selected = sector;
        updateSelected();
    }

    void updateSelected(){
        Sector sector = selected;
        Table stable = sectorTop;

        if(sector == null){
            if(SpacePlanets.isServerPlanet(state.planet)){
                buildServerPanel(stable);
            }else{
                stable.clear();
                stable.visible = false;
            }
            return;
        }
        stable.visible = true;

        if(SpacePlanets.isServerPlanet(sector.planet)){
            buildServerSectorPanel(stable, sector);
        }else{

            float x = stable.getX(Align.center), y = stable.getY(Align.center);
            stable.clear();
            stable.background(Styles.black6);

            stable.table(title -> {
                title.add("[accent]" + sector.name() + (debugSelect && (sector.info.name != null || sector.preset != null) ? " [lightgray](" + sector.id + ")" : "")).padLeft(3);
                if(sector.preset == null || (!sector.preset.requireUnlock)){
                    title.add().growX();

                    title.button(Icon.pencilSmall, Styles.clearNonei, () -> {
                       ui.showTextInput("@sectors.rename", "@name", 32, sector.name(), v -> {
                           sector.setName(v);
                           updateSelected();
                           rebuildList();
                       });
                    }).size(40f).padLeft(4);
                }

                var icon = sector.info.contentIcon != null ?
                    new TextureRegionDrawable(sector.info.contentIcon.uiIcon) :
                    Icon.icons.get(sector.info.icon + "Small");

                title.button(icon == null ? Icon.noneSmall : icon, Styles.clearNonei, iconSmall, () -> {
                    //TODO use IconSelectDialog
                    new Dialog(""){{
                        closeOnBack();
                        setFillParent(true);

                        Runnable refresh = () -> {
                            sector.saveInfo();
                            hide();
                            updateSelected();
                            rebuildList();
                        };

                        cont.pane(t -> {
                            resized(true, () -> {
                                t.clearChildren();
                                t.marginRight(19f);
                                t.defaults().size(48f);

                                t.button(Icon.none, Styles.squareTogglei, () -> {
                                    sector.info.icon = null;
                                    sector.info.contentIcon = null;
                                    refresh.run();
                                }).checked(sector.info.icon == null && sector.info.contentIcon == null);

                                int cols = (int)Math.min(20, Core.graphics.getWidth() / Scl.scl(52f));

                                int i = 1;
                                for(var key : accessibleIcons){
                                    var value = Icon.icons.get(key);

                                    t.button(value, Styles.squareTogglei, () -> {
                                        sector.info.icon = key;
                                        sector.info.contentIcon = null;
                                        refresh.run();
                                    }).checked(key.equals(sector.info.icon));

                                    if(++i % cols == 0) t.row();
                                }

                                for(ContentType ctype : defaultContentIcons){
                                    t.row();
                                    t.image().colspan(cols).growX().width(Float.NEGATIVE_INFINITY).height(3f).color(Pal.accent);
                                    t.row();

                                    i = 0;
                                    for(UnlockableContent u : content.getBy(ctype).<UnlockableContent>as()){
                                        if(!u.isHidden() && u.unlocked()){
                                            t.button(new TextureRegionDrawable(u.uiIcon), Styles.squareTogglei, iconMed, () -> {
                                                sector.info.icon = null;
                                                sector.info.contentIcon = u;
                                                refresh.run();
                                            }).checked(sector.info.contentIcon == u);

                                            if(++i % cols == 0) t.row();
                                        }
                                    }
                                }
                            });
                        });
                        buttons.button("@back", Icon.left, this::hide).size(210f, 64f);
                    }}.show();
                }).size(40f).tooltip("@sector.changeicon");
            }).row();

            stable.image().color(Pal.accent).fillX().height(3f).pad(3f).row();

            boolean locked = isLocked(sector);

            if(locked){
                stable.table(r -> {
                    r.add("@complete").colspan(2).left();
                    r.row();
                    for(Objective o : sector.preset.techNode.objectives){
                        if(o.complete()) continue;

                        r.add("> " + o.display()).color(Color.lightGray).left();
                        r.image(o.complete() ? Icon.ok : Icon.cancel, o.complete() ? Color.lightGray : Color.scarlet).padLeft(3);
                        r.row();
                    }
                }).row();
            }else if(!sector.hasBase()){
                stable.add(Core.bundle.get("sectors.threat") + " [accent]" + sector.displayThreat()).row();
            }

            if(sector.isAttacked()){
                addSurvivedInfo(sector, stable, false);
            }else if(sector.hasBase() && sector.planet.campaignRules.sectorInvasion && sector.near().contains(s -> s.hasEnemyBase() && (s.preset == null || !s.preset.requireUnlock))){
                stable.add("@sectors.vulnerable");
                stable.row();
            }else if(!sector.hasBase() && sector.hasEnemyBase()){
                stable.add("@sectors.enemybase");
                stable.row();
            }

            if(sector.save != null && sector.info.resources.any()){
                stable.table(t -> {
                    t.add("@sectors.resources").padRight(4);
                    for(UnlockableContent c : sector.info.resources){
                        if(c == null) continue; //apparently this is possible.
                        t.image(c.uiIcon).padRight(3).scaling(Scaling.fit).size(iconSmall);
                    }
                }).padLeft(10f).fillX().row();
            }

            //show which players are currently on this sector
            if(net.active()){
                Seq<String> names = new Seq<>();
                String sn = PartySystem.sectorName(sector);
                for(var e : PartySystem.playerSectors.entries()){
                    if(sn.equals(e.value)){
                        Player pl = Groups.player.getByID(e.key);
                        names.add(pl == null ? "[lightgray]?[]" : pl.name);
                    }
                }
                if(names.size > 0){
                    stable.table(t -> {
                        t.add("@sectors.players").padRight(4);
                        t.add(Strings.join(", ", names)).color(Color.lightGray);
                    }).padLeft(10f).fillX().row();
                }
            }

            //show stored items of captured sectors: live values on the host, synced snapshot on clients
            if(sector.hasBase() && !sector.isBeingPlayed()){
                ObjectMap<Item, Integer> stored = new ObjectMap<>();
                if(net.client()){
                    var snap = SectorSim.stockpiles.get(PartySystem.sectorName(sector));
                    if(snap != null){
                        for(var e2 : snap.entries()){
                            Item it = content.item(e2.key);
                            if(it != null && e2.value > 0) stored.put(it, e2.value);
                        }
                    }
                }else{
                    for(ItemStack s : sector.info.items){
                        if(s.amount > 0) stored.put(s.item, s.amount);
                    }
                }
                if(stored.size > 0){
                    stable.table(t -> {
                        t.add("@sectors.stockpiles").padRight(4).top();
                        t.pane(p -> {
                            p.left();
                            int i = 0;
                            for(var e2 : stored.entries()){
                                p.image(e2.key.uiIcon).scaling(Scaling.fit).size(iconSmall).padRight(2);
                                p.add(e2.value + "").color(Color.lightGray).padRight(6);
                                if(++i % 6 == 0) p.row();
                            }
                        }).left().maxHeight(60f);
                    }).padLeft(10f).fillX().row();
                }

                //show what this sector ships and where, so clients can see logistics on the map
                String destName = null;
                IntMap<Float> expRates = null;
                if(net.client()){
                    String dest = SectorSim.exportDest.get(PartySystem.sectorName(sector), "");
                    if(!dest.isEmpty()){
                        Sector ds = PartySystem.sectorFromName(dest);
                        destName = ds == null ? dest : ds.name();
                        expRates = SectorSim.exportRates.get(PartySystem.sectorName(sector));
                    }
                }else if(sector.info.destination != null && sector.info.destination != sector && sector.info.destination.hasBase()){
                    destName = sector.info.destination.name();
                    expRates = new IntMap<>();
                    for(var e2 : sector.info.export.entries()){
                        if(e2.value.mean > 0f) expRates.put(e2.key.id, e2.value.mean);
                    }
                }
                if(destName != null && expRates != null && expRates.size > 0){
                    String fname = destName;
                    IntMap<Float> frates = expRates;
                    stable.table(t -> {
                        t.add(Core.bundle.format("sectors.export", fname)).padRight(4).top();
                        t.pane(p -> {
                            p.left();
                            int i = 0;
                            for(var e2 : frates.entries()){
                                Item it = content.item(e2.key);
                                if(it == null) continue;
                                p.image(it.uiIcon).scaling(Scaling.fit).size(iconSmall).padRight(2);
                                p.add(e2.value + "/s").color(Color.lightGray).padRight(6);
                                if(++i % 5 == 0) p.row();
                            }
                        }).left().maxHeight(60f);
                    }).padLeft(10f).fillX().row();
                }
            }

            stable.row();

            if(sector.hasBase()){
                stable.button("@stats", Icon.info, Styles.cleart, () -> showStats(sector)).height(40f).fillX().row();
            }

            if((sector.hasBase() && mode == look) || canSelect(sector) || (sector.preset != null && sector.preset.alwaysUnlocked) || debugSelect){
                if(Vars.showSectorSubmissions){
                    String link = SectorSubmissions.getSectorThread(sector);
                    if(link != null){
                        stable.button("@sectors.viewsubmission", Icon.link, () -> {
                            Core.app.openURI(link);
                        }).growX().height(54f).minWidth(170f).padTop(2f).row();
                    }
                }

                boolean noCandidate = hasNoCandidate(sector) && !canRequestSector(sector);
                boolean clientLocked = isLocked(sector) && !canRequestSector(sector);

                stable.button(
                    mode == select ? "@sectors.select" :
                    //multiworld: a background world instance is also "being played", but the button
                    //must only say "Resume" when THIS player is actually in the sector; otherwise
                    //every alive sector showed "Resume" and clicking it just closed the dialog.
                    //NOTE: the check uses the LOCAL player's instance, not the globally active
                    //state - background worlds are activated in turn every frame, so Vars.state
                    //frequently points at somebody else's sector
                    localPlayerSector() == sector ? "@sectors.resume" :
                    sector.hasBase() ? "@sectors.go" :
                    clientLocked ? "@locked" :
                    noCandidate ? "@sectors.nolaunchcandidate" :
                    "@sectors.launch",
                    clientLocked ? Icon.lock : Icon.play, this::playSelected).growX().height(54f).minWidth(170f).padTop(4).disabled(clientLocked || noCandidate);
            }

            stable.pack();
            stable.setPosition(x, y, Align.center);

        }
        stable.act(0f);
    }

    /** Panel of a LAN server planet: name, address, players and a connect button. */
    void buildServerPanel(Table stable){
        float x = stable.getX(Align.center), y = stable.getY(Align.center);
        stable.clear();
        stable.visible = true;
        stable.background(Styles.black6);

        var host = SpacePlanets.hostOf(state.planet);

        stable.add("[accent]" + state.planet.localizedName).padLeft(3).row();
        stable.image().color(Pal.accent).fillX().height(3f).pad(3f).row();
        if(host != null){
            stable.add("[lightgray]" + host.address + ":" + host.port).left().row();
            stable.add(Core.bundle.format("space.players", host.players)).left().row();
        }

        SecState st = SpacePlanets.stateOf(state.planet);
        if(st != null && state.planet.hasGrid()){
            stable.add(Core.bundle.format("space.sectorsopen", st.open.size, st.info.sectors)).left().row();
            stable.add("@space.selectsector").left().row();
        }

        stable.button("@space.connect", Icon.play, () -> SpacePlanets.connect(state.planet)).growX().height(50f).pad(6f);

        stable.pack();
        stable.setPosition(x, y, Align.center);
        stable.act(0f);
    }

    boolean hasNoCandidate(Sector sector){
        return sector != sector.planet.getStartSector() && !sector.hasBase() && findLauncher(sector) == null;
    }

    /** Sector panel for a remote host's campaign planet: open/locked state,
     * objectives, players present and a connect button. */
    void buildServerSectorPanel(Table stable, Sector sector){
        float x = stable.getX(Align.center), y = stable.getY(Align.center);
        stable.clear();
        stable.visible = true;
        stable.background(Styles.black6);

        Planet planet = sector.planet;
        Planet real = SpacePlanets.sourcePlanet(planet);
        Sector realSector = real != null && sector.id < real.sectors.size ? real.sectors.get(sector.id) : null;
        String title = realSector != null && realSector.preset != null ? realSector.preset.localizedName :
            Core.bundle.get("sector." + planet.name + "." + sector.id, "Sector " + sector.id);

        stable.add("[accent]" + title).padLeft(3).row();
        stable.image().color(Pal.accent).fillX().height(3f).pad(3f).row();

        boolean open = SpacePlanets.isOpen(planet, sector.id);
        boolean base = SpacePlanets.hasBase(planet, sector.id);
        boolean playing = SpacePlanets.isPlaying(planet, sector.id);

        if(!open){
            stable.add("@space.sectorclosed").color(Color.gray).left().row();
        }else if(playing){
            stable.add("@space.sectorplaying").color(Pal.accent).left().row();
        }else if(base){
            stable.add("@space.sectorbase").color(Team.sharded.color).left().row();
        }else{
            stable.add("@space.sectoropen").color(Color.lightGray).left().row();
        }

        if(!open && realSector != null && realSector.preset != null && realSector.preset.techNode != null){
            stable.table(r -> {
                r.add("@space.sectorrequires").colspan(2).left();
                r.row();
                for(Objective o : realSector.preset.techNode.objectives){
                    r.add("> " + o.display()).color(Color.lightGray).left();
                    r.row();
                }
            }).row();
        }

        //show which players are currently on this sector
        if(net.active()){
            Seq<String> names = new Seq<>();
            String sn = planet.name + ":" + sector.id;
            if(SpacePlanets.sourceName(planet) != null){
                sn = SpacePlanets.sourceName(planet) + ":" + sector.id;
            }
            for(var e : PartySystem.playerSectors.entries()){
                if(sn.equals(e.value)){
                    Player pl = Groups.player.getByID(e.key);
                    names.add(pl == null ? "[lightgray]?[]" : pl.name);
                }
            }
            if(names.size > 0){
                stable.table(t -> {
                    t.add("@sectors.players").padRight(4);
                    t.add(Strings.join(", ", names)).color(Color.lightGray);
                }).padLeft(10f).fillX().row();
            }
        }

        stable.row();
        if(open){
            stable.button("@space.connect", Icon.play, () -> {
                SpacePlanets.connect(planet, sector.id);
                hide();
            }).growX().height(50f).pad(6f);
        }else{
            stable.button("@locked", Icon.lock, null).growX().height(50f).pad(6f).disabled(true);
        }

        stable.pack();
        stable.setPosition(x, y, Align.center);
        stable.act(0f);
    }

    /** @return the sector the LOCAL player is actually playing, or null.
     * Multiworld servers/background simulation activate every world in turn each frame,
     * so the globally active {@code Vars.state} often belongs to ANOTHER player's sector
     * (e.g. the world a remote client was just moved into). Anything that says "you are
     * here" - button text, click handling, map highlight - must use this instead. */
    Sector localPlayerSector(){
        if(!Vars.state.isGame()) return null;
        //plain client: their world is the only one they have
        if(net.client() || MultiWorld.instances.isEmpty()) return Vars.state.getSector();
        //server/desktop host: the world the local player's ENTITY lives in
        var inst = MultiWorld.instanceOf(Vars.player);
        return inst == null ? null : inst.sector;
    }

    boolean isLocked(Sector sector){
        return sector.preset != null && sector.preset.locked() && !sector.hasBase() && sector.preset.techNode != null;
    }

    /** Clients may request any named sector (even an unexplored one); the server decides.
     * Only purely procedural attack sectors without a base are rejected locally. */
    boolean canRequestSector(Sector sector){
        return net.client() && (sector.preset != null || sector.hasBase());
    }

    boolean canPlaySector(Sector sector){
        return !isLocked(sector) && !hasNoCandidate(sector);
    }

    void playSelected(){
        if(selected == null) return;

        Sector sector = selected;

        //remote host planets: connect directly through SpacePlanets, bypassing campaign logic
        if(mode == look && SpacePlanets.isServerPlanet(sector.planet)){
            if(SpacePlanets.isOpen(sector.planet, sector.id)){
                SpacePlanets.connect(sector.planet, sector.id);
                hide();
            }
            return;
        }

        if(net.client() && mode == look){
            if(sector.isBeingPlayed()){
                //already at this sector
                hide();
                return;
            }

            if(canRequestSector(sector)){
                //ask the server to place this player (and their party) into this sector;
                //the server redirects the client to a dedicated sector world if needed.
                //no popup: switching happens instantly and silently
                Call.requestSectorLaunch(sector.planet.name + ":" + sector.id);
                hide();
            }else{
                //fading top label instead of a fullscreen OK-dialog
                ui.showInfoFade("@party.clientlaunch");
            }
            return;
        }

        //multiworld: a sector simulated by a background world instance also reports
        //isBeingPlayed() == true, but that does NOT mean the LOCAL player is there.
        //Only skip the launch when this player is already in the sector; clicking a
        //background sector must travel there (requestSectorLaunchServer below), not
        //silently close the dialog (which made return travel impossible).
        //Again: compare against the LOCAL player's sector, never the globally active one.
        if(localPlayerSector() == sector){
            //already playing this sector locally
            hide();
            return;
        }

        if(sector.preset != null && sector.preset.requireUnlock && sector.preset.locked() && sector.preset.techNode != null && !sector.hasBase()){
            return;
        }

        boolean shouldHide = true;

        //party masters announce the launch so followers get pulled into the same sector
        if(net.active() && PartySystem.isMaster(player.id)){
            Call.partyLaunch(sector.planet.name + ":" + sector.id);
        }

        //save before launch.
        if(control.saves.getCurrent() != null && Vars.state.isGame() && mode != select){
            try{
                control.saves.getCurrent().save();
            }catch(Throwable e){
                e.printStackTrace();
                ui.showException("[accent]" + Core.bundle.get("savefail"), e);
            }
        }

        //v5 multiworld: when the HOST launches to another sector while hosting, only the
        //host travels - every other player keeps playing their own sector in-process.
        if(net.server() && Vars.state.isCampaign() && mode != select){
            //the desktop host cannot send client RPCs to itself, so call the server logic directly
            PartySystem.requestSectorLaunchServer(Vars.player, sector.planet.name + ":" + sector.id);
            hide();
            return;
        }

        if(mode == look && !sector.hasBase()){
            shouldHide = false;
            Sector from = findLauncher(sector);

            if(from == null){
                //clear loadout information, so only the basic loadout gets used
                universe.clearLoadoutInfo();
                //free launch.
                control.playSector(sector);
            }else{
                CoreBlock block = sector.allowLaunchSchematics() ? (from.info.bestCoreType instanceof CoreBlock b ? b : (CoreBlock)from.planet.defaultCore) : (CoreBlock)from.planet.defaultCore;

                loadouts.show(block, from, sector, () -> {
                    var loadout = universe.getLastLoadout();
                    var schemCore = loadout.findCore();
                    from.removeItems(loadout.requirements());
                    from.removeItems(universe.getLaunchResources());

                    Events.fire(new SectorLaunchLoadoutEvent(sector, from, loadout));

                    CoreBuild core = player.team().core();
                    if(core == null || settings.getBool("skipcoreanimation")){
                        //just... go there
                        control.playSector(from, sector);
                        //hide only after load screen is shown
                        Time.runTask(8f, this::hide);
                    }else{
                        //hide immediately so launch sector is visible
                        hide();

                        //allow planet dialog to finish hiding before actually launching
                        Time.runTask(5f, () -> {
                            Runnable doLaunch = () -> {
                                renderer.showLaunch(core);
                                //run with less delay, as the loading animation is delayed by several frames
                                Time.runTask(core.launchDuration() - 8f, () -> control.playSector(from, sector));
                            };

                            //load launchFrom sector right before launching so animation is correct
                            if(!from.isBeingPlayed()){
                                //run *after* the loading animation is done
                                Time.runTask(9f, doLaunch);
                                control.playSector(from);
                            }else{
                                doLaunch.run();
                            }
                        });
                    }
                });
            }
        }else if(mode == select || mode == planetLaunch){
            listener.get(sector);
        }else{
            //sector should have base here
            control.playSector(sector);
        }

        if(shouldHide) hide();
    }

    public enum Mode{
        /** Look around for existing sectors. Can only deploy. */
        look,
        /** Select a sector for some purpose. */
        select,
        /** Launch between planets. */
        planetLaunch
    }
}
