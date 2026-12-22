#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif

uniform vec2 resolution;
uniform float time;
uniform float orbTime;
uniform float audioLevel;
uniform float visualState;
uniform float orbVisibility;
uniform float transparentBackground;

#define ORB_RADIUS 0.28
#define ROTATION_SPEED 0.32
#define FLOW_SPEED 0.65
#define GLOW_POWER 1.5

#define PI 3.14159265359

float hash(vec2 p) {
    return fract(sin(dot(p, vec2(127.1, 311.7)))
                 * 43758.5453);
}

float noise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);

    f = f * f * (3.0 - 2.0 * f);

    return mix(
        mix(hash(i), hash(i + vec2(1.0, 0.0)), f.x),
        mix(hash(i + vec2(0.0, 1.0)),
            hash(i + vec2(1.0, 1.0)), f.x),
        f.y
    );
}

float fbm(vec2 p) {
    float value = 0.0;
    float amplitude = 0.5;

    for (int i = 0; i < 5; i++) {
        value += noise(p) * amplitude;
        p *= 2.03;
        amplitude *= 0.5;
    }

    return value;
}

void main(void) {
    vec2 uv = gl_FragCoord.xy / resolution.xy;

    // Match the Canvas Galaxy center while keeping the orb circular
    // and the same physical size on portrait and landscape screens.
    float minDimension = min(resolution.x, resolution.y);
    vec2 p = uv - vec2(0.5, 0.56);
    p *= resolution / minDimension;

    float t = time;
    float orbT = orbTime;
    float audio = clamp(audioLevel * 3.8, 0.0, 1.0);
    float state = clamp(floor(visualState + 0.5), 0.0, 3.0);
    float stateMotion = (state == 1.0 || state == 2.0) ? 1.35
            : (state == 3.0 ? 1.12 : 1.0);
    float radius = length(p);

    vec3 color = vec3(0.003, 0.006, 0.018);
    vec3 isolatedOrbColor = vec3(0.0);
    float isolatedOrbAlpha = 0.0;

    // Multi-layer flowing nebula: gentle rotation + warped drift make
    // the color clouds visibly travel while sharing the call freeze clock.
    vec2 nebulaPos = uv - vec2(0.5);
    float nebulaAngle = t * 0.035;
    mat2 nebulaRotation = mat2(cos(nebulaAngle), -sin(nebulaAngle),
            sin(nebulaAngle), cos(nebulaAngle));
    vec2 nebulaUv = nebulaRotation * (nebulaPos * vec2(5.0, 8.0));
    vec2 nebulaWarp = vec2(
            noise(nebulaUv * 0.72 + vec2(t * 0.12, -t * 0.09)),
            noise(nebulaUv * 0.72 + vec2(-t * 0.08, t * 0.11)));
    vec2 nebulaFlowUv = nebulaUv + (nebulaWarp - 0.5) * 2.2
            + vec2(t * 0.10, -t * 0.13);
    float nebulaA = noise(nebulaFlowUv);
    float nebulaB = noise(nebulaFlowUv * 1.55
            + vec2(-t * 0.075, t * 0.095));
    float nebulaC = noise(nebulaFlowUv * 0.48
            + vec2(t * 0.055, t * 0.07));
    float nebulaDensity = nebulaA * 0.48 + nebulaB * 0.32
            + nebulaC * 0.20;
    float nebulaFlow = smoothstep(0.34, 0.68, nebulaDensity);
    float nebulaCore = smoothstep(0.56, 0.82, nebulaDensity);
    vec3 nebulaColor = mix(
            vec3(0.025, 0.12, 0.38),
            vec3(0.30, 0.045, 0.48),
            smoothstep(0.34, 0.70, nebulaB));
    nebulaColor = mix(nebulaColor, vec3(0.025, 0.38, 0.62),
            smoothstep(0.48, 0.76, nebulaC) * 0.55);
    color += nebulaColor * nebulaFlow * 1.05;
    color += vec3(0.10, 0.30, 0.72) * nebulaCore * 0.48;

    vec2 starGrid = uv * vec2(115.0, 205.0)
            + vec2(t * 0.22, -t * 0.34);
    vec2 starCell = floor(starGrid);
    float starSeed = hash(starCell);
    float starShape = 1.0 - smoothstep(0.018, 0.075,
            length(fract(starGrid) - 0.5));
    float starTwinkle = 0.55 + 0.45
            * sin(t * (1.1 + starSeed * 2.4) + starSeed * 31.0);
    float movingStars = step(0.994, starSeed)
            * starShape * starTwinkle;
    color += vec3(0.30, 0.58, 1.0) * movingStars * 0.72;

    float halo = exp(-radius * 5.5);
    color += vec3(0.005, 0.035, 0.12) * halo * 0.5;

    if (orbVisibility > 0.5) {
    // Internal fluid motion continues independently, but the outer orb
    // only breathes while real microphone/speaker audio is active.
    float audioActivity = smoothstep(0.12, 0.42, audio);
    float statePulse = state == 1.0 ? 0.035 * sin(orbT * 2.6)
            : (state == 2.0 ? 0.045 * sin(orbT * 4.0) : 0.0);
    float breathing = (0.075 * sin(orbT * 5.0)
            + 0.025 * sin(orbT * 8.2 + 0.6)) * audioActivity;
    float orbRadius = ORB_RADIUS * (1.0 + statePulse + breathing
            + audio * 0.20 * audioActivity);
    float orb = 1.0 - smoothstep(
        orbRadius - 0.004,
        orbRadius + 0.004,
        radius
    );

    vec2 q = p / orbRadius;
    float r = length(q);
    float angle = atan(q.y, q.x);

    float rotation = angle + orbT * ROTATION_SPEED * stateMotion;
    vec2 flow = q * 3.0;

    flow += vec2(
        sin(rotation * 2.0 + orbT * FLOW_SPEED),
        cos(rotation * 3.0 - orbT * FLOW_SPEED)
    ) * 0.35;

    flow += vec2(sin(orbT * 0.3), cos(orbT * 0.25));

    float n1 = fbm(
        flow * 2.0 + vec2(orbT * 0.35, -orbT * 0.25)
    );

    float n2 = fbm(
        flow * 3.2 - vec2(orbT * 0.2, orbT * 0.4)
    );

    float waves = sin(
        rotation * 3.0 + n1 * 8.0 + orbT * FLOW_SPEED * 2.0
    );

    float fluid = n1 * 0.55 + n2 * 0.25 + waves * 0.20;

    float whiteMask = smoothstep(0.49, 0.72, fluid);

    vec3 deepBlue = vec3(0.008, 0.045, 0.25);
    vec3 electricBlue = vec3(0.015, 0.32, 1.0);
    vec3 cyan = vec3(0.12, 0.78, 1.0);
    vec3 white = vec3(0.88, 0.96, 1.0);
    if (state == 1.0) {
        deepBlue = vec3(0.10, 0.015, 0.22);
        electricBlue = vec3(0.55, 0.08, 0.95);
        cyan = vec3(1.0, 0.22, 0.66);
    } else if (state == 2.0) {
        deepBlue = vec3(0.0, 0.12, 0.20);
        electricBlue = vec3(0.0, 0.55, 0.95);
        cyan = vec3(0.15, 1.0, 0.62);
    } else if (state == 3.0) {
        deepBlue = vec3(0.025, 0.025, 0.22);
        electricBlue = vec3(0.12, 0.28, 1.0);
        cyan = vec3(0.72, 0.35, 1.0);
    }

    vec3 fluidColor = mix(
        deepBlue,
        electricBlue,
        smoothstep(0.20, 0.65, fluid)
    );

    fluidColor = mix(
        fluidColor,
        cyan,
        smoothstep(0.48, 0.78, fluid)
    );

    fluidColor = mix(fluidColor, white, whiteMask * 0.95);

    float depth = sqrt(max(0.0, 1.0 - r * r));
    float lighting = 0.55 + depth * 0.45;

    float highlight = pow(
        max(0.0, 1.0 - abs(fluid - 0.72) * 5.0),
        3.0
    );

    fluidColor += white * highlight * 0.25;

    float rim = pow(
        max(0.0, 1.0 - abs(r - 0.91) * 5.0),
        2.0
    );

    fluidColor += cyan * rim * 0.55;
    fluidColor *= 1.0 + audio * 0.22;

    color = mix(color, fluidColor * lighting, orb);

    float glow = exp(-pow((radius - orbRadius) * 18.0, 2.0));
    vec3 glowColor = state == 1.0 ? vec3(0.48, 0.08, 0.82)
            : (state == 2.0 ? vec3(0.0, 0.58, 0.62)
            : (state == 3.0 ? vec3(0.18, 0.12, 0.78)
            : vec3(0.015, 0.16, 0.65)));
    color += glowColor * glow * GLOW_POWER;

    // Premultiplied orb-only output lets the splash's full-screen
    // background remain visible through the TextureView's transparent area.
    isolatedOrbColor = fluidColor * lighting * orb
            + glowColor * glow * GLOW_POWER;
    isolatedOrbAlpha = clamp(orb + glow * GLOW_POWER, 0.0, 1.0);
    }

    if (transparentBackground > 0.5) {
        gl_FragColor = vec4(isolatedOrbColor, isolatedOrbAlpha);
    } else {
        gl_FragColor = vec4(color, 1.0);
    }
}
