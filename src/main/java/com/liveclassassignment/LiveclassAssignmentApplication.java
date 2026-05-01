package com.liveclassassignment;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan("com.liveclassassignment")
public class LiveclassAssignmentApplication {

    public static void main(String[] args) {
        SpringApplication.run(LiveclassAssignmentApplication.class, args);
    }

}
