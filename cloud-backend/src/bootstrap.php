<?php

declare(strict_types=1);

// Minimal PSR-4 autoloader for RmPos\Cloud\* (zero Composer dependency required on shared Hostinger hosting!)
spl_autoload_register(static function (string $class): void {
    $prefix = 'RmPos\\Cloud\\';
    if (!str_starts_with($class, $prefix)) {
        return;
    }
    $relative = str_replace('\\', '/', substr($class, strlen($prefix)));
    $file = __DIR__ . '/' . $relative . '.php';
    if (is_file($file)) {
        require_once $file;
    }
});

RmPos\Cloud\Config\Env::load();
