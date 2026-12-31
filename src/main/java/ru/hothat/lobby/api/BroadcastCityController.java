package ru.hothat.lobby.api;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.config.HotHatUser;
import ru.hothat.lobby.usecase.BroadcastCities;
import java.util.List;

@Hidden
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/lobby/broadcast-city")
@PreAuthorize("hasRole('USER')")
public class BroadcastCityController {
    private final BroadcastCities cities;
    public record City(@NotNull @Pattern(regexp="(?:[0-9]{13})?") String cityId) {}

    @GetMapping
    public City get(@AuthenticationPrincipal HotHatUser user) {
        return new City(cities.lookup(List.of(user.uid())).getOrDefault(user.uid(),""));
    }

    @PostMapping
    public City set(@AuthenticationPrincipal HotHatUser user, @Valid @RequestBody City city) {
        cities.set(user.uid(),city.cityId());
        return city;
    }
}
