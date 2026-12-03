package fr.spirit.horizon.live;

import org.json.JSONObject;
import java.util.function.Consumer;

interface CarCommand {
    void execute(int index, Consumer<JSONObject> complete);
}
