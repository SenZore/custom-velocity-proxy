<?php

use App\Models\Server;
use App\Repositories\Agent\DaemonPowerRepository;
use App\Repositories\Agent\DaemonServerRepository;
use Illuminate\Contracts\Console\Kernel;

header('Content-Type: application/json');

$secret = trim(@file_get_contents(__DIR__.'/control.secret') ?: '');
if ($secret === '' || !hash_equals('Bearer '.$secret, $_SERVER['HTTP_AUTHORIZATION'] ?? '')) {
    http_response_code(403);
    exit;
}

try {
    $servers = json_decode(file_get_contents(__DIR__.'/servers.json'), true, 32, JSON_THROW_ON_ERROR);
    if (!is_array($servers)) {
        throw new RuntimeException('Expected a server allowlist');
    }
} catch (Throwable $error) {
    error_log('SMP controller: invalid servers.json');
    http_response_code(503);
    exit;
}

$path = parse_url($_SERVER['REQUEST_URI'], PHP_URL_PATH);
$parts = explode('/', trim(is_string($path) ? $path : '', '/'));
[$key, $operation] = array_pad($parts, 2, '');
$uuid = $servers[$key] ?? (in_array($key, $servers, true) ? $key : null);
$method = $_SERVER['REQUEST_METHOD'];
if (count($parts) !== 2 || !is_string($uuid)
    || !preg_match('/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/D', $uuid)
    || !(($method === 'GET' && $operation === 'status')
        || ($method === 'POST' && in_array($operation, ['start', 'stop'], true)))) {
    http_response_code(404);
    exit;
}

try {
    $panel = getenv('SMP_PANEL_ROOT') ?: '/var/www/reviactyl';
    if (!chdir($panel)) {
        throw new RuntimeException('Panel directory unavailable');
    }
    require 'vendor/autoload.php';
    $app = require 'bootstrap/app.php';
    $app->make(Kernel::class)->bootstrap();

    $server = Server::where('uuid', $uuid)->firstOrFail();
    if ($server->status !== null) {
        http_response_code(409);
        exit;
    }
    if ($operation === 'status') {
        $data = $app->make(DaemonServerRepository::class)->setServer($server)->getDetails();
        echo json_encode([
            'state' => $data['state'] ?? 'unknown',
            'cpu' => (float) ($data['utilization']['cpu_absolute'] ?? 0),
            'ram' => (int) round(($data['utilization']['memory_bytes'] ?? 0) / 1048576),
        ], JSON_THROW_ON_ERROR);
        exit;
    }
    $app->make(DaemonPowerRepository::class)->setServer($server)->send($operation);
    http_response_code(204);
} catch (Throwable $error) {
    error_log('SMP controller: '.get_class($error));
    http_response_code(503);
}
