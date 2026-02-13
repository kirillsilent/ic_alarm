package app.alarm.web;

import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.views.ModelAndView;

@Controller
public class PagesController {

    @Get("/")
    public ModelAndView<Object> home() {
        return new ModelAndView<>("home", null);
    }

    @Get("/settings")
    public ModelAndView<Object> settings() {
        return new ModelAndView<>("alarm_settings", null);
    }
}

