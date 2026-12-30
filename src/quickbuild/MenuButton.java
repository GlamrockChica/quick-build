package quickbuild;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

/** Puts the settings button in Mod Menu. Only loaded if Mod Menu is there. */
public class MenuButton implements ModMenuApi {
    @Override public ConfigScreenFactory<?> getModConfigScreenFactory() { return Settings.Page::new; }
}
