package com.travelrewards.payment.chaos;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Runtime chaos control. A PUT replaces every knob and restarts the RNG from the given seed. */
@RestController
@RequestMapping("/admin/chaos")
public class ChaosController {

    private final ChaosEngine chaos;

    public ChaosController(ChaosEngine chaos) {
        this.chaos = chaos;
    }

    @GetMapping
    public ChaosSettings get() {
        return chaos.settings();
    }

    @PutMapping
    public ChaosSettings put(@Valid @RequestBody ChaosSettings settings) {
        chaos.update(settings);
        return chaos.settings();
    }

    @PostMapping("/reset")
    public ChaosSettings reset() {
        chaos.update(ChaosSettings.off());
        return chaos.settings();
    }
}
