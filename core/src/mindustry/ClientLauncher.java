package mindustry;

import arc.*;
import arc.assets.*;
import arc.assets.loaders.*;
import arc.audio.*;
import arc.files.*;
import arc.graphics.*;
import arc.graphics.Texture.*;
import arc.graphics.g2d.*;
import arc.input.InputProcessor;
import arc.math.*;
import arc.struct.Seq;
import arc.util.*;
import mindustry.ai.*;
import mindustry.audio.*;
import mindustry.content.TechTree;
import mindustry.core.*;
import mindustry.ctype.*;
import mindustry.game.EventType.*;
import mindustry.game.Saves.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.io.*;
import mindustry.maps.*;
import mindustry.mod.*;
import mindustry.net.*;
import mindustry.type.Planet;
import mindustry.ui.*;

import static arc.Core.*;
import static mindustry.Vars.*;

public abstract class ClientLauncher extends ApplicationCore implements Platform{
    private static final int loadingFPS = 20;

    private long nextFrame;
    private long beginTime;
    private long lastTargetFps = -1;
    private boolean finished = false;
    private boolean warnedUncapped = false;
    /** True while a mod hot-reload boot is in progress; guards against re-entry. */
    private boolean reloading = false;
    private LoadRenderer loader;

    @Override
    public void setup(){
        String dataDir = System.getProperty("mindustry.data.dir", OS.env("MINDUSTRY_DATA_DIR"));
        if(dataDir != null){
            Core.settings.setDataDirectory(files.absolute(dataDir));
        }

        checkLaunch();
        loadLogger();

        loader = new LoadRenderer();
        Events.fire(new ClientCreateEvent());

        loadFileLogger();
        platform = this;
        maxTextureSize = Gl.getInt(Gl.maxTextureSize);
        beginTime = Time.millis();

        //debug GL information
        Log.info("[GL] Version: @", graphics.getGLVersion());
        Log.info("[GL] Max texture size: @", maxTextureSize);
        Log.info("[GL] Using @ API.", gl30 != null ? "OpenGL 3" : "OpenGL 2");

        IntelGpuCheck.init(graphics.getGLVersion().vendorString);

        boolean isIntel = IntelGpuCheck.wasIntel();

        if(isIntel && !graphics.isGL30Available()) Log.warn("[GL] Intel GPU detected on previous launch. Due to memory corruption issues, OpenGL 3 support has been disabled for Intel GPUs. See issue #11041.");

        if(gl30 == null && !isIntel) Log.warn("[GL] Your device or video drivers do not support OpenGL 3. This will cause performance issues.");

        if(NvGpuInfo.hasMemoryInfo()) Log.info("[GL] Total available VRAM: @", Strings.formatByteCount(NvGpuInfo.getMaxMemoryKB() * 1000L));

        if(maxTextureSize < 4096) Log.warn("[GL] Your maximum texture size is below the recommended minimum of 4096. This will cause severe performance issues.");

        Log.info("[JAVA] Version: @", OS.javaVersion);

        if(Core.app.isAndroid()) Log.info("[ANDROID] API level: @", Core.app.getVersion());
        if(Core.app.isIOS()) Log.info("[iOS] OS version: @", Core.app.getVersion());

        long ram = Runtime.getRuntime().maxMemory();

        if(!OS.isIos) Log.info("[RAM] Available: @", Strings.formatByteCount(ram));

        Time.setDeltaProvider(() -> {
            float result = Core.graphics.getDeltaTime() * 60f;
            return (Float.isNaN(result) || Float.isInfinite(result)) ? 1f : Mathf.clamp(result, 0.0001f, maxDeltaClient);
        });

        UI.loadColors();
        batch = new SpriteBatch();

        loadPipeline();
    }

    /** Queues the standard asset & module boot pipeline.
     * This is called once on startup, and can be re-run after hotReloadMods() to rebuild all mods in-process. */
    private void loadPipeline(){
        assets = new AssetManager();
        assets.setLoader(Texture.class, "." + mapExtension, new MapPreviewLoader());

        tree = new FileTree();
        assets.setLoader(Sound.class, new SoundLoader(tree){
            @Override
            public void loadAsync(AssetManager manager, String fileName, Fi file, SoundParameter parameter){

            }

            @Override
            public Sound loadSync(AssetManager manager, String fileName, Fi file, SoundParameter parameter){
                if(parameter != null && parameter.sound != null){
                    parameter.sound.loadLazy(file);

                    return parameter.sound;
                }else{
                    Sound sound = new Sound();
                    sound.loadLazy(file);
                    return sound;
                }
            }
        });
        assets.setLoader(Music.class, new MusicLoader(tree){
            @Override
            public void loadAsync(AssetManager manager, String fileName, Fi file, MusicParameter parameter){}

            @Override
            public Music loadSync(AssetManager manager, String fileName, Fi file, MusicParameter parameter){
                if(parameter != null && parameter.music != null){
                    mainExecutor.submit(() -> {
                        try{
                            parameter.music.load(file);
                        }catch(Throwable t){
                            Log.err("Error loading music: " + file, t);
                        }
                    });

                    return parameter.music;
                }else{
                    Music music = new Music();

                    mainExecutor.submit(() -> {
                        try{
                            music.load(file);
                        }catch(Throwable t){
                            Log.err("Error loading music: " + file, t);
                        }
                    });

                    return music;
                }
            }
        });

        assets.load("sprites/error.png", Texture.class);
        atlas = TextureAtlas.blankAtlas();
        Vars.net = new Net(platform.getNet());
        MapPreviewLoader.setupLoaders();
        mods = new Mods();
        schematics = new Schematics();

        Fonts.loadSystemCursors();

        assets.load(new Vars());

        Fonts.loadDefaultFont();

        //load fallback atlas if max texture size is below 4096
        assets.load(new AssetDescriptor<>(maxTextureSize >= 4096 ? "sprites/sprites.aatls" : "sprites/fallback/sprites.aatls", TextureAtlas.class)).loaded = t -> atlas = t;
        assets.loadRun("maps", Map.class, () -> maps.loadPreviews());

        Musics.load();
        Sounds.load();

        assets.loadRun("contentcreate", Content.class, () -> {
            content.createBaseContent();
            content.loadColors();
        }, () -> {
            mods.loadScripts();
            content.createModContent();
        });

        assets.load(mods);
        assets.loadRun("mergeUI", PixmapPacker.class, () -> {}, () -> Fonts.mergeFontAtlas(atlas));

        add(logic = new Logic());
        add(control = new Control());
        add(renderer = new Renderer());
        add(ui = new UI());
        add(netServer = new NetServer());
        add(netClient = new NetClient());

        assets.load(schematics);

        assets.loadRun("contentinit", ContentLoader.class, () -> content.init(), () -> {
            content.load();
            mods.loadModPatches();
        });
        assets.loadRun("baseparts", BaseRegistry.class, () -> {}, () -> bases.load());

        Core.assets.load("sprites/schematic-background.png", Texture.class).loaded = t -> t.setWrap(TextureWrap.repeat);
    }

    /** Platform-specific event listeners registered before the first boot.
     * They get wiped by Events.clear() during a mod hot-reload, so launchers must re-register them here. */
    protected void registerPlatformEvents(){}

    /** Hot-reloads all mods in-process without restarting the application.
     * Unloads old mods, then re-queues the standard boot pipeline (content, scripts, sprites, UI, modules).
     * The loading screen is shown while the reload happens.
     * Must be called on the graphics thread while the game is in the menu. */
    public void hotReloadMods(){
        if(!clientLoaded || !finished){
            throw new IllegalStateException("Cannot hot-reload mods before the client is fully loaded.");
        }

        //guard against double triggers (multiple dialogs can queue a reload in the same frame)
        if(reloading){
            return;
        }
        reloading = true;

        Log.info("[mods] Hot-reloading mods in-process (@ loaded)...", mods.list().size);
        long start = Time.millis();

        //leave any active multiplayer session first
        if(net.active()){
            try{
                net.disconnect();
            }catch(Throwable t){
                Log.err(t);
            }
        }

        //mark launch as in-progress again, so a hard crash mid-reload disables mods on next launch
        try{
            if(launchIDFile != null) launchIDFile.writeString("go away");
        }catch(Throwable ignored){}

        //stop menu music so nothing from the old asset manager keeps playing during the reload
        if(!headless && Musics.menu != null){
            try{
                Musics.menu.stop();
            }catch(Throwable ignored){}
        }

        //dispose Planetfall space planets (they reference old content objects)
        try{
            SpacePlanets.resetForReload();
        }catch(Throwable t){
            Log.err(t);
        }

        //dispose planet meshes of the old content, they would otherwise leak VRAM
        if(content != null){
            for(Planet planet : content.planets()){
                try{
                    SpacePlanets.disposeMeshes(planet);
                }catch(Throwable ignored){}
            }
        }

        //release the old scripting engine
        if(mods.hasScripts()){
            try{
                mods.getScripts().dispose();
            }catch(Throwable t){
                Log.err(t);
            }
        }

        //dispose mod icons and close mod class loaders (allows jar files to be replaced or deleted)
        for(Mods.LoadedMod mod : mods.list()){
            mod.dispose();
            if(mod.loader != null && !android){
                try{
                    ClassLoaderCloser.close(mod.loader);
                }catch(Throwable t){
                    Log.err(t);
                }
            }
        }

        //clear static caches that would otherwise keep old content objects alive
        TechTree.roots.clear();
        TechTree.all.clear();

        //remove all event listeners; everything that matters is re-registered during the second boot
        Events.clear();

        //drop old input processors (the old scene, gesture detectors, input handlers); a new
        //scene is added when the UI loads. Keep the keyboard device: it is seeded into the
        //multiplexer by Arc's Input constructor and is the only source of polled keyboard
        //state (keyDown/keyTap/axis) - clearing it entirely leaves the game unable to see
        //any key presses after a reload (mouse still works, keyboard appears completely dead).
        //NOTE: Seq.remove(Boolf) removes only the FIRST match, so all stale processors must
        //be removed by index; anything left over (an old invisible Scene, for example) would
        //keep receiving input events ahead of the new UI and swallow all mouse clicks
        Seq<InputProcessor> processors = Core.input.getInputProcessors();
        InputProcessor keyboard = Core.input.getKeyboard();
        for(int i = processors.size - 1; i >= 0; i--){
            if(processors.get(i) != keyboard){
                processors.remove(i);
            }
        }
        if(processors.isEmpty()){
            //defensive: restore the keyboard device if it was somehow lost
            processors.add(keyboard);
        }

        //remove old modules, they get recreated by the pipeline below
        modules = new ApplicationListener[0];

        //unload everything from the first boot (old atlas textures, fonts, previews, sounds)
        try{
            assets.dispose();
        }catch(Throwable t){
            Log.err(t);
        }

        //re-queue the standard boot pipeline; it recreates tree/mods/schematics and all modules
        loadPipeline();

        //show the loading screen and let the normal update loop finish the boot
        loader = new LoadRenderer();
        finished = false;
        warnedUncapped = false;
        beginTime = Time.millis();

        //re-register platform-level listeners wiped by Events.clear()
        registerPlatformEvents();

        Log.info("[mods] Hot-reload queued, loading... (@)", Time.timeSinceMillis(start));
    }

    @Override
    public void add(ApplicationListener module){
        super.add(module);

        //autoload modules when necessary
        if(module instanceof Loadable l){
            assets.load(l);
        }
    }

    @Override
    public void resize(int width, int height){
        if(assets == null) return;

        if(!finished){
            Draw.proj().setOrtho(0, 0, width, height);
        }else{
            super.resize(width, height);
        }
    }

    @Override
    public void update(){
        PerfCounter.update.begin();

        int targetfps = ios ? 0 : Core.settings.getInt("fpscap", 120);

        //uncapped rendering with vsync off saturates the GPU, leaving no GPU time for the
        //desktop compositor - the whole desktop (cursor included) starts stuttering while
        //the FPS counter still shows high values. Clamp "unlimited" to a sane rate when
        //vsync is disabled; enable vsync to get refresh-rate pacing instead.
        if(!ios && targetfps > 240 && !Core.settings.getBool("vsync", true)){
            targetfps = 240;
            if(!warnedUncapped){
                warnedUncapped = true;
                Log.info("[perf] FPS limit 'none' with vsync off: clamping to 240 fps (unlimited rendering starves the desktop compositor on weak GPUs).");
            }
        }

        boolean changed = lastTargetFps != targetfps && lastTargetFps != -1;
        boolean limitFps = targetfps > 0 && targetfps <= 240;

        lastTargetFps = targetfps;

        if(limitFps && !changed){
            nextFrame += (1000 * 1000000) / targetfps;
        }else{
            nextFrame = Time.nanos();
        }

        if(!finished){
            if(loader != null){
                loader.draw();
            }
            if(assets.update(1000 / loadingFPS)){
                loader.dispose();
                loader = null;
                SoundPriority.init();
                reloading = false;
                for(ApplicationListener listener : modules){
                    listener.init();
                }
                mods.eachClass(Mod::init);
                finished = true;
                Events.fire(new ClientLoadEvent());
                Log.info("Total time to load: @ms", Time.timeSinceMillis(beginTime));
                clientLoaded = true;
                super.resize(graphics.getWidth(), graphics.getHeight());
                app.post(() -> app.post(() -> app.post(() -> app.post(() -> {
                    super.resize(graphics.getWidth(), graphics.getHeight());

                    //mark initialization as complete
                    finishLaunch();
                }))));
            }
        }else{
            asyncCore.begin();

            super.update();

            asyncCore.end();
        }

        if(limitFps){
            long current = Time.nanos();
            if(nextFrame > current){
                long toSleep = nextFrame - current;
                Threads.sleep(toSleep / 1000000, (int)(toSleep % 1000000));
            }
        }

        PerfCounter.update.end();

        long rawUpdate = PerfCounter.update.latestValueNs();
        for(var other : PerfCounter.displayedCounters){
            if(other != PerfCounter.other) rawUpdate -= other.latestValueNs();
        }
        PerfCounter.other.add(rawUpdate);

        for(var counter : PerfCounter.all){
            counter.checkUpdate();
        }
    }

    @Override
    public void exit(){
        //on graceful exit, finish the launch normally.
        Vars.finishLaunch();
    }

    @Override
    public void init(){
        nextFrame = Time.nanos();
        setup();
    }

    @Override
    public void resume(){
        if(finished){
            super.resume();
        }
    }

    @Override
    public void pause(){
        //when the user tabs out on mobile, the exit() event doesn't fire reliably - in that case, just assume they're about to kill the app
        //this isn't 100% reliable but it should work for most cases
        if(mobile){
            Vars.finishLaunch();
        }
        if(finished){
            super.pause();
        }
    }

    @Override
    public void fileDropped(Fi file){
        if(OS.isIos || OS.isAndroid) return;

        if(file.extEquals(saveExtension) || file.extEquals(schematicExtension)){
            handleFileImport(file);
        }
    }

    public static void runOnClientLoad(Runnable run){
        if(clientLoaded){
            run.run();
        }else{
            Events.on(ClientLoadEvent.class, e -> run.run());
        }
    }

    /** Can be called from any thread. The file must exist and not have any permission nonsense guarding it. */
    public static void handleFileImport(Fi file){
        Core.app.post(() -> {
            try{
                if(Schematics.isSchematic(file)){
                    ui.schematics.show();
                    ui.schematics.importAndShow(file);
                }else{
                    SaveMeta meta = SaveIO.getMeta(file);
                    if(!meta.isMap()){ //open save
                        if(meta.rules.sector == null){
                            //not sure if this is a great idea, but leaving the editor open would lead to catastrophic bugs
                            if(ui.editor.isShown()) ui.editor.hide();
                            if(ui.maps.isShown()) ui.maps.hide();

                            SaveSlot slot = control.saves.importSave(file);
                            ui.load.runLoadSave(slot);
                        }else{
                            ui.showErrorMessage("@save.nocampaign");
                        }
                    }else{ //open map
                        if(!ui.maps.isShown()) ui.maps.show();
                        ui.maps.tryImportMap(file, result -> ui.maps.showMap(result));
                    }
                }
            }catch(Throwable e){
                Log.err("Failed to import file", e);
                ui.showException("@save.import.invalid", e);
            }
        });
    }
}
