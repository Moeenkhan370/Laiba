#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif

uniform vec2 resolution;
uniform float time;
uniform float audioLevel;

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

    vec2 p = uv - 0.5;
    p.x *= resolution.x / resolution.y;

    float t = time;
    float audio = clamp(audioLevel * 3.8, 0.0, 1.0);
    float radius = length(p);

    vec3 color = vec3(0.003, 0.006, 0.018);

    float halo = exp(-radius * 5.5);
    color += vec3(0.005, 0.035, 0.12) * halo * 0.5;

    // Internal fluid motion continues independently, but the outer orb
    // only breathes while real microphone/speaker audio is active.
    float audioActivity = smoothstep(0.12, 0.42, audio);
    float breathing = (0.075 * sin(t * 5.0)
            + 0.025 * sin(t * 8.2 + 0.6)) * audioActivity;
    float orbRadius = ORB_RADIUS
            * (1.0 + breathing + audio * 0.20 * audioActivity);
    float orb = 1.0 - smoothstep(
        orbRadius - 0.004,
        orbRadius + 0.004,
        radius
    );

    vec2 q = p / orbRadius;
    float r = length(q);
    float angle = atan(q.y, q.x);

    float rotation = angle + t * ROTATION_SPEED;
    vec2 flow = q * 3.0;

    flow += vec2(
        sin(rotation * 2.0 + t * FLOW_SPEED),
        cos(rotation * 3.0 - t * FLOW_SPEED)
    ) * 0.35;

    flow += vec2(sin(t * 0.3), cos(t * 0.25));

    float n1 = fbm(
        flow * 2.0 + vec2(t * 0.35, -t * 0.25)
    );

    float n2 = fbm(
        flow * 3.2 - vec2(t * 0.2, t * 0.4)
    );

    float waves = sin(
        rotation * 3.0 + n1 * 8.0 + t * FLOW_SPEED * 2.0
    );

    float fluid = n1 * 0.55 + n2 * 0.25 + waves * 0.20;

    float whiteMask = smoothstep(0.49, 0.72, fluid);

    vec3 deepBlue = vec3(0.008, 0.045, 0.25);
    vec3 electricBlue = vec3(0.015, 0.32, 1.0);
    vec3 cyan = vec3(0.12, 0.78, 1.0);
    vec3 white = vec3(0.88, 0.96, 1.0);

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
    color += vec3(0.015, 0.16, 0.65) * glow * GLOW_POWER;

    gl_FragColor = vec4(color, 1.0);
}
