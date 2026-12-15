package com.stokr.scoreboard;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Every paper strategy against its written pass/fail rule. */
@RestController
@RequiredArgsConstructor
public class ScoreboardController {

    private final Scoreboard scoreboard;

    @GetMapping("/api/scoreboard")
    public Map<String, Object> board() {
        return scoreboard.board();
    }
}
