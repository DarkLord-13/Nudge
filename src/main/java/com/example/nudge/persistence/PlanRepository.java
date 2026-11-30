package com.example.nudge.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import com.example.nudge.persistence.Plan;

public interface PlanRepository extends JpaRepository<Plan, String> {
}
